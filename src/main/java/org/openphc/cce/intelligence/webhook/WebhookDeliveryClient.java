package org.openphc.cce.intelligence.webhook;

import tools.jackson.databind.JsonNode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.openphc.cce.intelligence.config.IntelligenceProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.netty.http.client.HttpClientRequest;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class WebhookDeliveryClient {

    private final WebClient webClient;
    private final IntelligenceProperties properties;
    private final MeterRegistry meterRegistry;

    /** Longest receiver answer kept in {@code delivery_result.errorMessage}. */
    static final int MAX_RECORDED_BODY_CHARS = 4000;

    /**
     * Delivers a FHIR payload to the webhook endpoint with a bounded retry.
     * Supports per-adaptor overrides for the read timeout ({@code timeoutMs}) and retries.
     * Computes HMAC-SHA256 signature if webhookSecret is configured.
     *
     * <p>Retry policy: a transient failure — HTTP 5xx, 408, 429, or no answer at all (timeout, connection
     * refused) — is retried up to {@code maxAttempts} calls in total, {@code retryInterval} apart. Any
     * other answer that is not 2xx (a 3xx redirect, any other 4xx) is final and not retried. Only a 2xx
     * is a success; its body is not read. A failure carries the receiver's status and its answer (or the
     * transport error), so a failed delivery says why it failed.
     */
    public WebhookResult deliver(JsonNode payload, String endpointUrl, UUID deliveryId,
                                  UUID intelligenceEventId, JsonNode adaptorConfig) {
        RetryPolicy policy = RetryPolicy.forAdaptor(adaptorConfig, properties.getWebhook());
        int maxAttempts = policy.maxAttempts();
        int retryInterval = policy.intervalMs();
        String adaptorName = resolveAdaptorName(endpointUrl);

        Timer.Sample timerSample = Timer.start(meterRegistry);
        String body = payload.toString();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                WebClient.RequestBodySpec request = webClient.post()
                        .uri(endpointUrl)
                        .header(HttpHeaders.CONTENT_TYPE, "application/fhir+json")
                        .header("X-CCE-Intelligence-Delivery-Id", deliveryId.toString())
                        .header("X-CCE-Intelligence-Event-Id", intelligenceEventId.toString())
                        .httpRequest(httpRequest -> applyReadTimeout(httpRequest, policy.readTimeout()));

                // HMAC-SHA256 signature if webhookSecret configured
                if (adaptorConfig != null && adaptorConfig.has("webhookSecret")
                        && !adaptorConfig.get("webhookSecret").isNull()) {
                    String secret = adaptorConfig.get("webhookSecret").asString();
                    String signature = computeHmacSha256(secret, body);
                    request.header("X-CCE-Signature-256", "sha256=" + signature);
                }

                // Add adaptor auth headers from config
                if (adaptorConfig != null && adaptorConfig.has("authHeader") && adaptorConfig.has("authValue")) {
                    String headerName = adaptorConfig.get("authHeader").asString();
                    String headerValue = adaptorConfig.get("authValue").asString();
                    request.header(headerName, headerValue);
                }
                if (adaptorConfig != null && adaptorConfig.has("customHeaders") && adaptorConfig.get("customHeaders").isObject()) {
                    adaptorConfig.get("customHeaders").properties().forEach(entry ->
                            request.header(entry.getKey(), entry.getValue().asString()));
                }

                // A 4xx/5xx raises WebClientResponseException below. The success body is not read:
                // a receiver may answer with any amount, and only the status matters.
                ResponseEntity<Void> response = request.bodyValue(body)
                        .retrieve()
                        .toBodilessEntity()
                        .block();
                if (response == null) {
                    throw new IllegalStateException("No answer from the receiver");
                }
                if (!response.getStatusCode().is2xxSuccessful()) {
                    log.warn("Non-2xx answer from webhook, not retried: status={}, url={}, deliveryId={}",
                            response.getStatusCode().value(), endpointUrl, deliveryId);
                    return stopTimer(timerSample, adaptorName, WebhookResult.failure(
                            response.getStatusCode().value(), describeNotSuccess(response), attempt));
                }

                return stopTimer(timerSample, adaptorName,
                        WebhookResult.success(response.getStatusCode().value(), attempt));

            } catch (WebClientResponseException ex) {
                int status = ex.getStatusCode().value();
                String answer = describe(ex);

                if (!isRetryable(status)) {
                    log.warn("Non-retryable error from webhook: status={}, url={}, deliveryId={}",
                            status, endpointUrl, deliveryId);
                    return stopTimer(timerSample, adaptorName, WebhookResult.failure(status, answer, attempt));
                }

                log.warn("Retryable error from webhook: status={}, url={}, attempt={}/{}",
                        status, endpointUrl, attempt, maxAttempts);

                if (attempt < maxAttempts) {
                    sleep(retryInterval);
                } else {
                    return stopTimer(timerSample, adaptorName, WebhookResult.failure(status, answer, attempt));
                }

            } catch (Exception ex) {
                log.warn("Webhook delivery error: url={}, attempt={}/{}, error={}",
                        endpointUrl, attempt, maxAttempts, ex.getMessage());

                if (attempt < maxAttempts) {
                    sleep(retryInterval);
                } else {
                    String error = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getName();
                    return stopTimer(timerSample, adaptorName, WebhookResult.failure(0, truncate(error), attempt));
                }
            }
        }

        // Unreachable: the loop runs at least once and every last attempt returns.
        return stopTimer(timerSample, adaptorName, WebhookResult.failure(0, "Max attempts exceeded", maxAttempts));
    }

    /**
     * Waits at most {@code readTimeout} for the receiver's answer on this request: the adaptor's
     * {@code timeoutMs}, or the global read timeout. A call past it counts as "no answer" and is retried.
     */
    private static void applyReadTimeout(ClientHttpRequest httpRequest, Duration readTimeout) {
        if (httpRequest.getNativeRequest() instanceof HttpClientRequest nettyRequest) {
            nettyRequest.responseTimeout(readTimeout);
        }
    }

    /** Whether an HTTP answer may succeed on a later attempt: 5xx, 408 Request Timeout, 429 Too Many Requests. */
    static boolean isRetryable(int status) {
        return status >= 500 || status == 408 || status == 429;
    }

    /** The receiver's answer for the record: its body, or the status line when the body is empty. */
    private static String describe(WebClientResponseException ex) {
        String responseBody = ex.getResponseBodyAsString();
        return truncate(responseBody != null && !responseBody.isBlank() ? responseBody : ex.getMessage());
    }

    /** Why a non-error answer that is not 2xx (in practice a 3xx) failed: redirects are not followed. */
    private static String describeNotSuccess(ResponseEntity<Void> response) {
        String message = "Receiver answered " + response.getStatusCode() + ", which is not a 2xx success."
                + " Redirects are not followed.";
        String location = response.getHeaders().getFirst(HttpHeaders.LOCATION);
        return truncate(location != null ? message + " Location: " + location : message);
    }

    static String truncate(String text) {
        if (text == null || text.length() <= MAX_RECORDED_BODY_CHARS) {
            return text;
        }
        return text.substring(0, MAX_RECORDED_BODY_CHARS) + "…[truncated]";
    }

    private String resolveAdaptorName(String endpointUrl) {
        try {
            return new java.net.URI(endpointUrl).getHost();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private String computeHmacSha256(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec keySpec = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(keySpec);
            byte[] hash = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            log.error("Failed to compute HMAC-SHA256 signature", e);
            throw new RuntimeException("HMAC computation failed", e);
        }
    }

    private WebhookResult stopTimer(Timer.Sample sample, String adaptorName, WebhookResult result) {
        sample.stop(Timer.builder("cce.intelligence.webhook.duration")
                .description("Webhook response time")
                .tag("adaptor_name", adaptorName)
                .register(meterRegistry));
        return result;
    }

    private void sleep(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
