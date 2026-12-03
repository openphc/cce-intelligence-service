package org.openphc.cce.intelligence.engine;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openphc.cce.intelligence.domain.entity.DestinationAdaptorMapping;
import org.openphc.cce.intelligence.domain.entity.IntelligenceDelivery;
import org.openphc.cce.intelligence.domain.entity.ReceiverAdaptor;
import org.openphc.cce.intelligence.domain.enums.IntelligenceDeliveryStatus;
import org.openphc.cce.intelligence.domain.repository.IntelligenceDeliveryRepository;
import org.openphc.cce.intelligence.kafka.model.IntelligenceTriggerEvent;
import org.openphc.cce.intelligence.service.IntelligenceDeliveryAuditService;
import org.openphc.cce.intelligence.webhook.WebhookDeliveryClient;
import org.openphc.cce.intelligence.webhook.WebhookResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * {@link ActionDispatcher} always ends a delivery it started in DELIVERED or FAILED, with the outcome
 * recorded — even when sending it blows up, which used to leave it EXECUTING for ever.
 */
class ActionDispatcherTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final Map<UUID, IntelligenceDelivery> table = new HashMap<>();
    private IntelligenceDeliveryRepository repository;
    private WebhookDeliveryClient webhookClient;
    private IntelligenceDeliveryAuditService auditService;
    private SimpleMeterRegistry meterRegistry;
    private ActionDispatcher dispatcher;
    private IntelligenceTriggerEvent event;
    private DestinationAdaptorMapping mapping;

    @BeforeEach
    void setUp() {
        repository = mock(IntelligenceDeliveryRepository.class);
        when(repository.save(any())).thenAnswer(inv -> {
            IntelligenceDelivery d = inv.getArgument(0);
            if (d.getId() == null) d.setId(UUID.randomUUID());
            table.put(d.getId(), d);
            return d;
        });
        when(repository.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(table.get(inv.<UUID>getArgument(0))));
        FhirPayloadBuilder payloadBuilder = mock(FhirPayloadBuilder.class);
        when(payloadBuilder.buildPayload(any(), any())).thenReturn(MAPPER.createObjectNode());
        webhookClient = mock(WebhookDeliveryClient.class);
        auditService = mock(IntelligenceDeliveryAuditService.class);
        meterRegistry = new SimpleMeterRegistry();
        dispatcher = new ActionDispatcher(repository, payloadBuilder, webhookClient, auditService,
                meterRegistry, new TransactionTemplate(mock(PlatformTransactionManager.class)));

        event = IntelligenceTriggerEvent.builder()
                .intelligenceEventId(UUID.randomUUID()).actionDefinitionId(UUID.randomUUID())
                .actionType("ServiceRequest").severity("high").subject("Patient/x")
                .protocolCanonical("http://example.org/pd|1").actionId("a1").intelligenceDestination("OPENMRS")
                .build();
        ReceiverAdaptor adaptor = ReceiverAdaptor.builder()
                .definition(MAPPER.readTree("{\"resourceType\":\"Endpoint\",\"address\":\"http://receiver.test/x\"}"))
                .build();
        mapping = DestinationAdaptorMapping.builder().id(UUID.randomUUID()).receiverAdaptor(adaptor).build();
    }

    private IntelligenceDelivery onlyDelivery() {
        assertThat(table).hasSize(1);
        return table.values().iterator().next();
    }

    @Test
    @DisplayName("a 4xx answer ends FAILED with the receiver's status and answer")
    void refusedIsFailedWithAnswer() {
        when(webhookClient.deliver(any(), any(), any(), any(), any()))
                .thenReturn(WebhookResult.failure(422, "{\"error\":\"unsupported\"}", 1));

        dispatcher.dispatch(event, mapping);

        IntelligenceDelivery d = onlyDelivery();
        assertThat(d.getStatus()).isEqualTo(IntelligenceDeliveryStatus.FAILED);
        assertThat(d.getAttemptCount()).isEqualTo(1);
        assertThat(d.getDeliveryResult().get("httpStatus").asInt()).isEqualTo(422);
        assertThat(d.getDeliveryResult().get("errorMessage").asString()).contains("unsupported");
    }

    @Test
    @DisplayName("an exception while sending ends FAILED with the error, not EXECUTING for ever")
    void sendingBlowsUp() {
        when(webhookClient.deliver(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("boom"));

        dispatcher.dispatch(event, mapping);

        IntelligenceDelivery d = onlyDelivery();
        assertThat(d.getStatus()).isEqualTo(IntelligenceDeliveryStatus.FAILED);
        assertThat(d.getDeliveryResult().get("errorMessage").asString()).contains("boom");
        ArgumentCaptor<UUID> id = ArgumentCaptor.forClass(UUID.class);
        verify(auditService).logEvent(id.capture(), eq("FAILED"), any());
        assertThat(id.getValue()).isEqualTo(d.getId());
    }

    @Test
    @DisplayName("an adaptor without an address ends FAILED, not EXECUTING for ever")
    void adaptorWithoutAddress() {
        mapping.getReceiverAdaptor().setDefinition(MAPPER.readTree("{\"resourceType\":\"Endpoint\"}"));

        dispatcher.dispatch(event, mapping);

        IntelligenceDelivery d = onlyDelivery();
        assertThat(d.getStatus()).isEqualTo(IntelligenceDeliveryStatus.FAILED);
        assertThat(d.getDeliveryResult().get("errorMessage").asString()).isNotBlank();
        verifyNoInteractions(webhookClient);
    }

    @Test
    @DisplayName("a 2xx answer ends DELIVERED")
    void delivered() {
        when(webhookClient.deliver(any(), any(), any(), any(), any())).thenReturn(WebhookResult.success(202, 1));

        dispatcher.dispatch(event, mapping);

        IntelligenceDelivery d = onlyDelivery();
        assertThat(d.getStatus()).isEqualTo(IntelligenceDeliveryStatus.DELIVERED);
        assertThat(d.getDeliveredAt()).isNotNull();
    }

    /** Makes the receiver answer {@code answer}, after the delivery was closed as {@code closedAs} meanwhile. */
    private void answerAfterClosed(WebhookResult answer, IntelligenceDeliveryStatus closedAs, JsonNode closedResult) {
        when(webhookClient.deliver(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            IntelligenceDelivery d = table.get(inv.<UUID>getArgument(2));
            d.setStatus(closedAs);
            d.setDeliveryResult(closedResult);
            return answer;
        });
    }

    @Test
    @DisplayName("a success that arrives after the delivery was cancelled keeps it CANCELLED, with no audit or counter")
    void lateSuccessKeepsCancelled() {
        JsonNode abandoned = MAPPER.createObjectNode().put("abandoned", true);
        answerAfterClosed(WebhookResult.success(200, 1), IntelligenceDeliveryStatus.CANCELLED, abandoned);

        dispatcher.dispatch(event, mapping);

        IntelligenceDelivery d = onlyDelivery();
        assertThat(d.getStatus()).isEqualTo(IntelligenceDeliveryStatus.CANCELLED);
        assertThat(d.getDeliveredAt()).isNull();
        assertThat(d.getDeliveryResult()).isEqualTo(abandoned);
        verify(auditService, never()).logEvent(any(), eq("DELIVERED"), any());
        assertThat(meterRegistry.find("cce.intelligence.deliveries.delivered").counter()).isNull();
    }

    @Test
    @DisplayName("a failure that arrives after the sweep closed the delivery keeps the sweep's record, with no second FAILED")
    void lateFailureKeepsAbandoned() {
        JsonNode abandoned = MAPPER.createObjectNode().put("abandoned", true);
        answerAfterClosed(WebhookResult.failure(503, "down", 9), IntelligenceDeliveryStatus.FAILED, abandoned);

        dispatcher.dispatch(event, mapping);

        IntelligenceDelivery d = onlyDelivery();
        assertThat(d.getStatus()).isEqualTo(IntelligenceDeliveryStatus.FAILED);
        assertThat(d.getDeliveryResult()).isEqualTo(abandoned);
        assertThat(d.getAttemptCount()).isZero();
        verify(auditService, never()).logEvent(any(), eq("FAILED"), any());
        assertThat(meterRegistry.find("cce.intelligence.deliveries.failed").counter()).isNull();
    }
}
