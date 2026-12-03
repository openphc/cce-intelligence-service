package org.openphc.cce.intelligence.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "cce.intelligence")
@Getter
@Setter
public class IntelligenceProperties {

    private Webhook webhook = new Webhook();
    private Delivery delivery = new Delivery();

    @Getter
    @Setter
    public static class Webhook {
        private int connectTimeoutMs = 5000;
        private int readTimeoutMs = 10000;
        private int retryAttempts = 3;
        private int retryIntervalMs = 2000;
    }

    /**
     * Recovery of deliveries that never reached a final state. A delivery is PENDING/EXECUTING only while
     * its dispatch is running, which is bounded by the webhook retry policy (at most
     * retry-attempts x (connect + read timeout + retry interval), under a minute by default). One still
     * PENDING/EXECUTING long after that was abandoned — the service stopped or crashed mid-delivery — and
     * is marked FAILED with an explanation, so nothing is left half done for ever. It is not resent:
     * the receiver may already have acted on it.
     */
    @Getter
    @Setter
    public static class Delivery {
        /** Whether the periodic sweep runs at all. */
        private boolean staleSweepEnabled = true;
        /** How long a delivery may stay PENDING/EXECUTING before it counts as abandoned. */
        private int staleAfterMinutes = 30;
        /** Pause between sweeps. */
        private long staleSweepIntervalMs = 300_000;
        /** Most deliveries one sweep closes (the rest wait for the next sweep). */
        private int staleSweepBatchSize = 500;
    }
}
