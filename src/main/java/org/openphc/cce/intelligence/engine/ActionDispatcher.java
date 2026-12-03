package org.openphc.cce.intelligence.engine;

import tools.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.openphc.cce.intelligence.domain.entity.DestinationAdaptorMapping;
import org.openphc.cce.intelligence.domain.entity.IntelligenceDelivery;
import org.openphc.cce.intelligence.domain.enums.ActionType;
import org.openphc.cce.intelligence.domain.enums.IntelligenceDeliveryStatus;
import org.openphc.cce.intelligence.domain.enums.IntelligenceSeverity;
import org.openphc.cce.intelligence.domain.repository.IntelligenceDeliveryRepository;
import org.openphc.cce.intelligence.kafka.model.IntelligenceTriggerEvent;
import org.openphc.cce.intelligence.service.IntelligenceDeliveryAuditService;
import org.openphc.cce.intelligence.webhook.WebhookDeliveryClient;
import org.openphc.cce.intelligence.webhook.WebhookResult;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

@Slf4j
@Component
public class ActionDispatcher {

    private final IntelligenceDeliveryRepository intelligenceDeliveryRepository;
    private final FhirPayloadBuilder fhirPayloadBuilder;
    private final WebhookDeliveryClient webhookDeliveryClient;
    private final IntelligenceDeliveryAuditService auditService;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate transactionTemplate;

    public ActionDispatcher(IntelligenceDeliveryRepository intelligenceDeliveryRepository,
                            FhirPayloadBuilder fhirPayloadBuilder,
                            WebhookDeliveryClient webhookDeliveryClient,
                            IntelligenceDeliveryAuditService auditService,
                            MeterRegistry meterRegistry,
                            TransactionTemplate transactionTemplate) {
        this.intelligenceDeliveryRepository = intelligenceDeliveryRepository;
        this.fhirPayloadBuilder = fhirPayloadBuilder;
        this.webhookDeliveryClient = webhookDeliveryClient;
        this.auditService = auditService;
        this.meterRegistry = meterRegistry;
        this.transactionTemplate = transactionTemplate;
    }

    public void dispatch(IntelligenceTriggerEvent event, DestinationAdaptorMapping mapping) {
        UUID mappingId = mapping.getId();

        // Phase 1: Create delivery record in transaction
        IntelligenceDelivery delivery = transactionTemplate.execute(status -> {
            // Idempotency guard
            if (intelligenceDeliveryRepository.existsByIntelligenceEventIdAndDestinationAdaptorMappingId(
                    event.getIntelligenceEventId(), mappingId)) {
                log.debug("Delivery already exists for eventId={}, mappingId={}",
                        event.getIntelligenceEventId(), mappingId);
                return null;
            }

            IntelligenceDelivery d = IntelligenceDelivery.builder()
                    .intelligenceEventId(event.getIntelligenceEventId())
                    .actionDefinitionId(event.getActionDefinitionId())
                    .destinationAdaptorMappingId(mappingId)
                    .actionType(resolveActionType(event))
                    .status(IntelligenceDeliveryStatus.PENDING)
                    .subject(event.getSubject())
                    .protocolCanonical(event.getProtocolCanonical())
                    .actionId(event.getActionId())
                    .severity(IntelligenceSeverity.valueOf(event.getSeverity().toUpperCase()))
                    .destination(event.getIntelligenceDestination())
                    .fhirPayload(fhirPayloadBuilder.buildPayload(event, null))
                    .build();

            d = intelligenceDeliveryRepository.save(d);
            auditService.logEvent(d.getId(), "CREATED", null);

            // Rebuild payload with actual delivery ID and set to EXECUTING
            JsonNode payload = fhirPayloadBuilder.buildPayload(event, d.getId());
            d.setFhirPayload(payload);
            d.setStatus(IntelligenceDeliveryStatus.EXECUTING);
            d = intelligenceDeliveryRepository.save(d);
            auditService.logEvent(d.getId(), "DISPATCHED", null);

            return d;
        });

        if (delivery == null) {
            return; // Already dispatched (idempotent)
        }

        UUID deliveryId = delivery.getId();
        ActionType actionType = delivery.getActionType();

        // Record dispatched metric
        Counter.builder("cce.intelligence.deliveries.dispatched")
                .description("Deliveries dispatched to adaptors")
                .tag("action_type", actionType.name())
                .tag("severity", delivery.getSeverity().name())
                .register(meterRegistry)
                .increment();

        // Phase 2: HTTP call OUTSIDE transaction. The delivery is committed as EXECUTING by now, so
        // whatever goes wrong here must still end in phase 3 — an exception escaping would leave it
        // EXECUTING for ever (the engine swallows it and the idempotency guard stops a redelivery).
        String endpointUrl = null;
        WebhookResult result;
        try {
            endpointUrl = mapping.getReceiverAdaptor().getDefinition().get("address").asString();
            JsonNode adaptorConfig = mapping.getReceiverAdaptor().getConfig();
            result = webhookDeliveryClient.deliver(
                    delivery.getFhirPayload(), endpointUrl, deliveryId, event.getIntelligenceEventId(), adaptorConfig);
        } catch (RuntimeException e) {
            log.error("Delivery could not be sent: deliveryId={}, endpoint={}", deliveryId, endpointUrl, e);
            result = WebhookResult.failure(0, "Delivery could not be sent: " + e, 0);
        }
        final String endpoint = endpointUrl;
        final WebhookResult outcome = result;

        // Phase 3: Record the outcome in transaction
        transactionTemplate.executeWithoutResult(status -> recordOutcome(deliveryId, actionType, endpoint, outcome));
    }

    /**
     * Records the receiver's answer on the delivery, if it is still EXECUTING.
     *
     * <p>The row is read under a lock, as {@link StaleDeliveryReaper} does. A dispatch that ran longer
     * than the stale limit may already be closed: marked FAILED (abandoned), and maybe then CANCELLED by
     * hand. That closed state stays. The late answer is only logged: no audit event, no counter.
     */
    private void recordOutcome(UUID deliveryId, ActionType actionType, String endpoint, WebhookResult outcome) {
        IntelligenceDelivery d = intelligenceDeliveryRepository.findByIdForUpdate(deliveryId).orElseThrow();
        if (d.getStatus() != IntelligenceDeliveryStatus.EXECUTING) {
            log.warn("Delivery result arrived after the delivery was closed; keeping it {}: deliveryId={}, endpoint={},"
                            + " success={}, httpStatus={}, attempts={}",
                    d.getStatus(), deliveryId, endpoint, outcome.isSuccess(), outcome.getHttpStatus(), outcome.getAttempts());
            return;
        }

        d.setAttemptCount(outcome.getAttempts());
        d.setDeliveryResult(outcome.toJsonNode());
        if (outcome.isSuccess()) {
            markDelivered(d, actionType, endpoint, outcome);
        } else {
            markFailed(d, actionType, endpoint, outcome);
        }
        intelligenceDeliveryRepository.save(d);
    }

    private void markDelivered(IntelligenceDelivery d, ActionType actionType, String endpoint, WebhookResult outcome) {
        d.setStatus(IntelligenceDeliveryStatus.DELIVERED);
        d.setDeliveredAt(OffsetDateTime.now());
        auditService.logEvent(d.getId(), "DELIVERED", outcome.toJsonNode());
        Counter.builder("cce.intelligence.deliveries.delivered")
                .description("Successful deliveries")
                .tag("action_type", actionType.name())
                .register(meterRegistry)
                .increment();
        log.info("Delivery successful: deliveryId={}, endpoint={}", d.getId(), endpoint);
    }

    private void markFailed(IntelligenceDelivery d, ActionType actionType, String endpoint, WebhookResult outcome) {
        d.setStatus(IntelligenceDeliveryStatus.FAILED);
        auditService.logEvent(d.getId(), "FAILED", outcome.toJsonNode());
        Counter.builder("cce.intelligence.deliveries.failed")
                .description("Failed deliveries")
                .tag("action_type", actionType.name())
                .register(meterRegistry)
                .increment();
        log.warn("Delivery failed: deliveryId={}, endpoint={}, error={}", d.getId(), endpoint, outcome.getErrorMessage());
    }

    private ActionType resolveActionType(IntelligenceTriggerEvent event) {
        String fhirKind = event.getActionType();
        return ActionType.valueOf(fhirKind);
    }
}
