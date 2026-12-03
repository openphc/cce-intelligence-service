package org.openphc.cce.intelligence.webhook;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openphc.cce.intelligence.config.IntelligenceProperties;
import org.openphc.cce.intelligence.config.WebClientConfig;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The adaptor's {@code config.timeoutMs} is the read timeout of each call. This runs the real HTTP client
 * (as {@link WebClientConfig} builds it) against a slow local receiver.
 */
class WebhookDeliveryClientTimeoutTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final long RECEIVER_DELAY_MS = 1500;

    private final AtomicInteger calls = new AtomicInteger();
    private ExecutorService executor;
    private HttpServer receiver;
    private WebhookDeliveryClient client;

    @BeforeEach
    void setUp() throws IOException {
        executor = Executors.newCachedThreadPool();
        receiver = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        receiver.setExecutor(executor);
        receiver.createContext("/hook", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            try {
                Thread.sleep(RECEIVER_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        receiver.start();

        IntelligenceProperties properties = new IntelligenceProperties();
        properties.getWebhook().setReadTimeoutMs(10_000); // global: far longer than the receiver's delay
        properties.getWebhook().setRetryAttempts(3);
        properties.getWebhook().setRetryIntervalMs(0);
        client = new WebhookDeliveryClient(new WebClientConfig().webClient(properties), properties,
                new SimpleMeterRegistry());
    }

    @AfterEach
    void tearDown() {
        receiver.stop(0);
        executor.shutdownNow();
    }

    private WebhookResult deliver(String adaptorConfig) {
        String url = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook";
        return client.deliver(MAPPER.createObjectNode().put("resourceType", "Task"), url, UUID.randomUUID(),
                UUID.randomUUID(), MAPPER.readTree(adaptorConfig));
    }

    @Test
    @DisplayName("a receiver slower than the adaptor's timeoutMs times out, is retried, then fails as no answer")
    void slowerThanAdaptorTimeout() {
        long start = System.nanoTime();

        WebhookResult result = deliver("{\"timeoutMs\":200}");

        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getHttpStatus()).isZero();
        assertThat(result.getAttempts()).isEqualTo(3);
        assertThat(calls).hasValue(3);
        assertThat(elapsedMs).as("each call stops at timeoutMs, not at the receiver's delay").isLessThan(RECEIVER_DELAY_MS);
    }

    @Test
    @DisplayName("a receiver within the adaptor's timeoutMs is delivered on the first call")
    void withinAdaptorTimeout() {
        WebhookResult result = deliver("{\"timeoutMs\":5000}");

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getHttpStatus()).isEqualTo(200);
        assertThat(calls).hasValue(1);
    }
}
