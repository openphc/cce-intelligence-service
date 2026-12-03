package org.openphc.cce.intelligence.engine;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.openphc.cce.intelligence.config.IntelligenceProperties;
import org.openphc.cce.intelligence.domain.entity.IntelligenceDelivery;
import org.openphc.cce.intelligence.domain.enums.IntelligenceDeliveryStatus;
import org.openphc.cce.intelligence.domain.repository.IntelligenceDeliveryRepository;
import org.openphc.cce.intelligence.service.IntelligenceDeliveryAuditService;
import org.openphc.cce.intelligence.webhook.WebhookResult;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Closes deliveries that were abandoned half done.
 *
 * <p>{@link ActionDispatcher} commits a delivery as EXECUTING before it calls the receiver and records
 * the outcome afterwards. If the service stops, crashes or loses its database in between, the delivery
 * stays EXECUTING (or PENDING) for ever: nothing resumes it, and the idempotency guard stops the trigger
 * from creating a new one. This sweep marks such a delivery FAILED once it is older than
 * {@code cce.intelligence.delivery.stale-after-minutes}, recording why. It does not resend it — the
 * receiver may already have acted on it — so a person decides whether to deliver it again.
 */
@Slf4j
@Component
public class StaleDeliveryReaper {

    static final List<IntelligenceDeliveryStatus> UNFINISHED =
            List.of(IntelligenceDeliveryStatus.PENDING, IntelligenceDeliveryStatus.EXECUTING);

    private final IntelligenceDeliveryRepository deliveryRepository;
    private final IntelligenceDeliveryAuditService auditService;
    private final TransactionTemplate transactionTemplate;
    private final IntelligenceProperties properties;
    private final Counter abandonedCounter;

    public StaleDeliveryReaper(IntelligenceDeliveryRepository deliveryRepository,
                               IntelligenceDeliveryAuditService auditService,
                               TransactionTemplate transactionTemplate,
                               IntelligenceProperties properties,
                               MeterRegistry meterRegistry) {
        this.deliveryRepository = deliveryRepository;
        this.auditService = auditService;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.abandonedCounter = Counter.builder("cce.intelligence.deliveries.abandoned")
                .description("Deliveries left PENDING/EXECUTING past the stale limit and marked FAILED")
                .register(meterRegistry);
    }

    @Scheduled(initialDelayString = "${cce.intelligence.delivery.stale-sweep-initial-delay-ms:60000}",
            fixedDelayString = "${cce.intelligence.delivery.stale-sweep-interval-ms:300000}")
    public void sweep() {
        if (!properties.getDelivery().isStaleSweepEnabled()) {
            return;
        }
        try {
            reapStale(OffsetDateTime.now());
        } catch (RuntimeException e) {
            log.warn("Stale delivery sweep failed: {}", e.getMessage(), e);
        }
    }

    /** Marks FAILED every delivery left unfinished for longer than the stale limit. Returns how many. */
    public int reapStale(OffsetDateTime now) {
        IntelligenceProperties.Delivery config = properties.getDelivery();
        OffsetDateTime cutoff = now.minusMinutes(Math.max(1, config.getStaleAfterMinutes()));
        List<IntelligenceDelivery> stale = deliveryRepository.findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                UNFINISHED, cutoff, PageRequest.of(0, Math.max(1, config.getStaleSweepBatchSize())));

        int closed = 0;
        for (IntelligenceDelivery candidate : stale) {
            Boolean done = transactionTemplate.execute(tx -> close(candidate, cutoff));
            if (Boolean.TRUE.equals(done)) {
                closed++;
            }
        }
        if (closed > 0) {
            log.warn("Marked {} abandoned deliveries FAILED (left PENDING/EXECUTING since before {})", closed, cutoff);
        }
        return closed;
    }

    private boolean close(IntelligenceDelivery candidate, OffsetDateTime cutoff) {
        // Re-read under a row lock: the dispatcher may have finished it, or another replica closed it.
        IntelligenceDelivery d = deliveryRepository.findByIdForUpdate(candidate.getId()).orElse(null);
        if (d == null || !UNFINISHED.contains(d.getStatus()) || !d.getUpdatedAt().isBefore(cutoff)) {
            return false;
        }
        JsonNode result = abandonedResult(d);
        log.warn("Delivery abandoned: deliveryId={}, status={}, since={}", d.getId(), d.getStatus(), d.getUpdatedAt());
        d.setStatus(IntelligenceDeliveryStatus.FAILED);
        d.setDeliveryResult(result);
        deliveryRepository.save(d);
        auditService.logEvent(d.getId(), "FAILED", result);
        abandonedCounter.increment();
        return true;
    }

    /**
     * The result of an abandoned delivery. It has no {@code attempts}: calls are only counted when the
     * dispatch ends, so how many were made before it stopped is unknown.
     */
    static JsonNode abandonedResult(IntelligenceDelivery d) {
        String message = "Abandoned: left " + d.getStatus() + " since " + d.getUpdatedAt()
                + " with no outcome recorded (the service stopped or failed mid-delivery). Not resent"
                + " automatically, as the receiver may already have acted on it.";
        ObjectNode node = (ObjectNode) WebhookResult.failure(0, message, 0).toJsonNode();
        node.remove("attempts");
        node.put("abandoned", true);
        return node;
    }
}
