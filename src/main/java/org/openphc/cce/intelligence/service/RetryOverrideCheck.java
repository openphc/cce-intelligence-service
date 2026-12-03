package org.openphc.cce.intelligence.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.openphc.cce.intelligence.config.IntelligenceProperties;
import org.openphc.cce.intelligence.webhook.RetryPolicy;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Duration;

/**
 * Warns when an adaptor's {@code retryOverride} or {@code timeoutMs} lets one delivery run past the stale limit.
 *
 * <p>Such a delivery is closed as abandoned by the stale sweep while it is still running. Its real
 * answer then arrives too late and is only logged. The adaptor is still saved: this is a warning.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetryOverrideCheck {

    private final IntelligenceProperties properties;

    public void warnIfOutlivesStaleLimit(String adaptorName, JsonNode config) {
        boolean outlives;
        try {
            outlives = outlivesStaleLimit(config);
        } catch (RuntimeException e) {
            // A malformed override must not block saving the adaptor: this is only a warning.
            log.warn("Adaptor '{}': could not read retryOverride or timeoutMs: {}", adaptorName, e.getMessage());
            return;
        }
        if (outlives) {
            log.warn("Adaptor '{}': retryOverride and timeoutMs let one delivery take up to {}, longer than"
                            + " cce.intelligence.delivery.stale-after-minutes ({} min). Such a delivery is closed as"
                            + " abandoned before its answer arrives. Lower maxAttempts, intervalMs or timeoutMs.",
                    adaptorName, longestDispatch(config), properties.getDelivery().getStaleAfterMinutes());
        }
    }

    boolean outlivesStaleLimit(JsonNode config) {
        Duration staleLimit = Duration.ofMinutes(Math.max(1, properties.getDelivery().getStaleAfterMinutes()));
        return longestDispatch(config).compareTo(staleLimit) >= 0;
    }

    private Duration longestDispatch(JsonNode config) {
        return RetryPolicy.forAdaptor(config, properties.getWebhook()).longestDispatch(properties.getWebhook());
    }
}
