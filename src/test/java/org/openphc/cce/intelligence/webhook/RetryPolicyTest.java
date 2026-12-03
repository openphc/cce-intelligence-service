package org.openphc.cce.intelligence.webhook;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openphc.cce.intelligence.config.IntelligenceProperties;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link RetryPolicy} takes each value from the adaptor's config, else from the global webhook settings. */
class RetryPolicyTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    // Defaults: 5 s connect, 10 s read, 3 calls, 2 s apart.
    private final IntelligenceProperties.Webhook webhook = new IntelligenceProperties().getWebhook();

    @Test
    @DisplayName("with no adaptor config, the global settings apply")
    void globalDefaults() {
        RetryPolicy policy = RetryPolicy.forAdaptor(null, webhook);

        assertThat(policy).isEqualTo(new RetryPolicy(3, 2000, 10000));
        // 3 x (5 s + 10 s) + 2 x 2 s
        assertThat(policy.longestDispatch(webhook)).isEqualTo(Duration.ofSeconds(49));
    }

    @Test
    @DisplayName("longestDispatch uses the adaptor's timeoutMs as the read timeout")
    void adaptorTimeout() {
        RetryPolicy policy = RetryPolicy.forAdaptor(
                MAPPER.readTree("{\"timeoutMs\":1000,\"retryOverride\":{\"maxAttempts\":2,\"intervalMs\":500}}"), webhook);

        assertThat(policy.readTimeout()).isEqualTo(Duration.ofSeconds(1));
        // 2 x (5 s + 1 s) + 1 x 0.5 s
        assertThat(policy.longestDispatch(webhook)).isEqualTo(Duration.ofMillis(12_500));
    }

    @Test
    @DisplayName("a timeoutMs of 0 or less falls back to the global read timeout")
    void nonPositiveTimeoutIgnored() {
        assertThat(RetryPolicy.forAdaptor(MAPPER.readTree("{\"timeoutMs\":0}"), webhook).readTimeoutMs()).isEqualTo(10000);
        assertThat(RetryPolicy.forAdaptor(MAPPER.readTree("{\"timeoutMs\":-5}"), webhook).readTimeoutMs()).isEqualTo(10000);
    }
}
