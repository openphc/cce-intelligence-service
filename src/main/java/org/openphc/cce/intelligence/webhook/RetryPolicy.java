package org.openphc.cce.intelligence.webhook;

import org.openphc.cce.intelligence.config.IntelligenceProperties;
import tools.jackson.databind.JsonNode;

import java.time.Duration;

/**
 * How one delivery calls its receiver: how many calls, how long to wait for each answer, and the
 * pause between calls.
 *
 * <p>Each value comes from the adaptor's {@code config} when it sets one ({@code retryOverride.maxAttempts},
 * {@code retryOverride.intervalMs}, {@code timeoutMs}), else from {@code cce.intelligence.webhook.*}.
 * There is always at least one call. A {@code timeoutMs} of 0 or less is ignored.
 */
public record RetryPolicy(int maxAttempts, int intervalMs, int readTimeoutMs) {

    public static RetryPolicy forAdaptor(JsonNode adaptorConfig, IntelligenceProperties.Webhook defaults) {
        JsonNode override = adaptorConfig != null ? adaptorConfig.get("retryOverride") : null;
        int maxAttempts = override != null && override.has("maxAttempts")
                ? override.get("maxAttempts").asInt() : defaults.getRetryAttempts();
        int intervalMs = override != null && override.has("intervalMs")
                ? override.get("intervalMs").asInt() : defaults.getRetryIntervalMs();
        return new RetryPolicy(Math.max(1, maxAttempts), Math.max(0, intervalMs), readTimeoutMs(adaptorConfig, defaults));
    }

    private static int readTimeoutMs(JsonNode adaptorConfig, IntelligenceProperties.Webhook defaults) {
        int timeoutMs = adaptorConfig != null && adaptorConfig.has("timeoutMs")
                ? adaptorConfig.get("timeoutMs").asInt() : 0;
        return timeoutMs > 0 ? timeoutMs : defaults.getReadTimeoutMs();
    }

    public Duration readTimeout() {
        return Duration.ofMillis(readTimeoutMs);
    }

    /** The longest one delivery can take: every call runs to its timeouts, with a pause between calls. */
    public Duration longestDispatch(IntelligenceProperties.Webhook webhook) {
        long perCall = (long) webhook.getConnectTimeoutMs() + readTimeoutMs;
        return Duration.ofMillis(maxAttempts * perCall + (maxAttempts - 1L) * intervalMs);
    }
}
