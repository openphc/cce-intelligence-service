package org.openphc.cce.intelligence.webhook;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openphc.cce.intelligence.config.IntelligenceProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.ConnectException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The delivery retry policy: transient failures (5xx, 408, 429, no answer) are retried a bounded number
 * of times; any other answer that is not 2xx (3xx, other 4xx) is final at once; every failure records
 * the receiver's answer.
 */
class WebhookDeliveryClientTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNode PAYLOAD = MAPPER.createObjectNode().put("resourceType", "ServiceRequest");

    private final AtomicInteger calls = new AtomicInteger();
    private final Deque<Supplier<Mono<ClientResponse>>> answers = new ArrayDeque<>();
    private IntelligenceProperties properties;
    private WebhookDeliveryClient client;

    @BeforeEach
    void setUp() {
        properties = new IntelligenceProperties();
        properties.getWebhook().setRetryAttempts(3);
        properties.getWebhook().setRetryIntervalMs(0);
        WebClient webClient = WebClient.builder()
                .exchangeFunction(request -> {
                    calls.incrementAndGet();
                    Supplier<Mono<ClientResponse>> next = answers.size() > 1 ? answers.poll() : answers.peek();
                    return next.get();
                })
                .build();
        client = new WebhookDeliveryClient(webClient, properties, new SimpleMeterRegistry());
    }

    private void answer(HttpStatus status, String body) {
        answers.add(() -> Mono.just(ClientResponse.create(status).header("Content-Type", "application/json")
                .body(body).build()));
    }

    private void answer(int status) {
        answers.add(() -> Mono.just(ClientResponse.create(HttpStatusCode.valueOf(status)).build()));
    }

    private WebhookResult deliver(JsonNode adaptorConfig) {
        return client.deliver(PAYLOAD, "http://receiver.test/api/v1/openmrs/fhir", UUID.randomUUID(), UUID.randomUUID(),
                adaptorConfig);
    }

    @Test
    @DisplayName("a 2xx is delivered on the first call and records the receiver's status")
    void accepted() {
        answer(HttpStatus.ACCEPTED, "{}");

        WebhookResult result = deliver(null);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getHttpStatus()).isEqualTo(202);
        assertThat(result.getAttempts()).isEqualTo(1);
    }

    @Test
    @DisplayName("a 4xx fails at once, without retry, and records the receiver's answer")
    void clientErrorIsFinal() {
        answer(HttpStatus.UNPROCESSABLE_CONTENT, "{\"error\":\"unsupported resource type\"}");

        WebhookResult result = deliver(null);

        assertThat(calls).hasValue(1);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getHttpStatus()).isEqualTo(422);
        assertThat(result.getAttempts()).isEqualTo(1);
        assertThat(result.getErrorMessage()).contains("unsupported resource type");
    }

    @Test
    @DisplayName("a 5xx is retried up to retry-attempts calls in total, then fails with the last answer")
    void serverErrorIsRetriedThenFails() {
        answer(HttpStatus.SERVICE_UNAVAILABLE, "{\"error\":\"openmrs down\"}");

        WebhookResult result = deliver(null);

        assertThat(calls).hasValue(3);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getHttpStatus()).isEqualTo(503);
        assertThat(result.getAttempts()).isEqualTo(3);
        assertThat(result.getErrorMessage()).contains("openmrs down");
    }

    @Test
    @DisplayName("a 5xx followed by a 2xx is delivered on the retry")
    void serverErrorThenSuccess() {
        answer(HttpStatus.SERVICE_UNAVAILABLE, "{}");
        answer(HttpStatus.ACCEPTED, "{}");

        WebhookResult result = deliver(null);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getAttempts()).isEqualTo(2);
    }

    @Test
    @DisplayName("429 and 408 are transient and retried")
    void tooManyRequestsIsRetried() {
        answer(HttpStatus.TOO_MANY_REQUESTS, "");
        answer(HttpStatus.REQUEST_TIMEOUT, "");
        answer(HttpStatus.ACCEPTED, "{}");

        WebhookResult result = deliver(null);

        assertThat(calls).hasValue(3);
        assertThat(result.isSuccess()).isTrue();
    }

    @Test
    @DisplayName("an answer with an empty body still records why it failed")
    void emptyBodyStillExplained() {
        answer(HttpStatus.NOT_FOUND, "");

        WebhookResult result = deliver(null);

        assertThat(result.getHttpStatus()).isEqualTo(404);
        assertThat(result.getErrorMessage()).isNotBlank().contains("404");
        assertThat(result.toJsonNode().get("errorMessage").asString()).isNotBlank();
    }

    @Test
    @DisplayName("no answer at all (connection refused) is retried, then fails with status 0 and the error")
    void noAnswerIsRetriedThenFails() {
        answers.add(() -> Mono.error(new ConnectException("Connection refused")));

        WebhookResult result = deliver(null);

        assertThat(calls).hasValue(3);
        assertThat(result.getHttpStatus()).isZero();
        assertThat(result.getErrorMessage()).contains("Connection refused");
    }

    @Test
    @DisplayName("a per-adaptor maxAttempts override is honoured, and one below 1 still makes one call")
    void maxAttemptsOverride() {
        answer(HttpStatus.BAD_GATEWAY, "{}");

        WebhookResult five = deliver(MAPPER.readTree("{\"retryOverride\":{\"maxAttempts\":5,\"intervalMs\":0}}"));
        assertThat(five.getAttempts()).isEqualTo(5);

        calls.set(0);
        WebhookResult zero = deliver(MAPPER.readTree("{\"retryOverride\":{\"maxAttempts\":0,\"intervalMs\":0}}"));
        assertThat(calls).hasValue(1);
        assertThat(zero.getAttempts()).isEqualTo(1);
        assertThat(zero.getHttpStatus()).isEqualTo(502);
    }

    @Test
    @DisplayName("a huge receiver answer is truncated before it is stored")
    void hugeAnswerIsTruncated() {
        answer(HttpStatus.BAD_REQUEST, "x".repeat(WebhookDeliveryClient.MAX_RECORDED_BODY_CHARS * 3));

        WebhookResult result = deliver(null);

        assertThat(result.getErrorMessage().length()).isLessThan(WebhookDeliveryClient.MAX_RECORDED_BODY_CHARS + 20);
    }

    @Test
    @DisplayName("a 3xx is not followed and not retried: it fails after one call, with the status and Location")
    void redirectIsFinalFailure() {
        answers.add(() -> Mono.just(ClientResponse.create(HttpStatus.FOUND)
                .header("Location", "https://elsewhere.test/hook").build()));

        WebhookResult result = deliver(null);

        assertThat(calls).hasValue(1);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getHttpStatus()).isEqualTo(302);
        assertThat(result.getAttempts()).isEqualTo(1);
        assertThat(result.getErrorMessage()).contains("302").contains("https://elsewhere.test/hook");
    }

    @Test
    @DisplayName("a 2xx with a body larger than the 256 KB codec limit is still delivered: the body is not read")
    void largeSuccessBodyIsDelivered() {
        answer(HttpStatus.OK, "x".repeat(300 * 1024));

        WebhookResult result = deliver(null);

        assertThat(calls).hasValue(1);
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getHttpStatus()).isEqualTo(200);
    }

    @ParameterizedTest(name = "{0} fails after exactly one call")
    @ValueSource(ints = {400, 404, 405, 415, 422})
    @DisplayName("a 4xx other than 408 and 429 is not retried")
    void clientErrorIsCalledOnce(int status) {
        answer(status);

        WebhookResult result = deliver(null);

        assertThat(calls).hasValue(1);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getHttpStatus()).isEqualTo(status);
        assertThat(result.getAttempts()).isEqualTo(1);
    }
}
