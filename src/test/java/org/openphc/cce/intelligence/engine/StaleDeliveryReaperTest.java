package org.openphc.cce.intelligence.engine;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openphc.cce.intelligence.config.IntelligenceProperties;
import org.openphc.cce.intelligence.domain.entity.IntelligenceDelivery;
import org.openphc.cce.intelligence.domain.enums.IntelligenceDeliveryStatus;
import org.openphc.cce.intelligence.domain.repository.IntelligenceDeliveryRepository;
import org.openphc.cce.intelligence.service.IntelligenceDeliveryAuditService;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** {@link StaleDeliveryReaper} closes deliveries left PENDING/EXECUTING past the stale limit as FAILED. */
class StaleDeliveryReaperTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-03T10:00:00Z");

    private IntelligenceDeliveryRepository repository;
    private IntelligenceDeliveryAuditService auditService;
    private IntelligenceProperties properties;
    private StaleDeliveryReaper reaper;

    @BeforeEach
    void setUp() {
        repository = mock(IntelligenceDeliveryRepository.class);
        auditService = mock(IntelligenceDeliveryAuditService.class);
        properties = new IntelligenceProperties();
        reaper = new StaleDeliveryReaper(repository, auditService,
                new TransactionTemplate(mock(PlatformTransactionManager.class)), properties, new SimpleMeterRegistry());
    }

    private IntelligenceDelivery delivery(IntelligenceDeliveryStatus status, OffsetDateTime updatedAt) {
        IntelligenceDelivery d = new IntelligenceDelivery();
        d.setId(UUID.randomUUID());
        d.setStatus(status);
        d.setUpdatedAt(updatedAt);
        when(repository.findByIdForUpdate(d.getId())).thenReturn(Optional.of(d));
        return d;
    }

    private void candidates(IntelligenceDelivery... ds) {
        when(repository.findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(any(), any(), any(Pageable.class)))
                .thenReturn(List.of(ds));
    }

    @Test
    @DisplayName("deliveries left PENDING or EXECUTING past the limit end FAILED, explained and audited")
    void closesAbandoned() {
        IntelligenceDelivery pending = delivery(IntelligenceDeliveryStatus.PENDING, NOW.minusMonths(6));
        IntelligenceDelivery executing = delivery(IntelligenceDeliveryStatus.EXECUTING, NOW.minusHours(2));
        candidates(pending, executing);

        assertThat(reaper.reapStale(NOW)).isEqualTo(2);

        for (IntelligenceDelivery d : List.of(pending, executing)) {
            assertThat(d.getStatus()).isEqualTo(IntelligenceDeliveryStatus.FAILED);
            assertThat(d.getDeliveryResult().get("success").asBoolean()).isFalse();
            assertThat(d.getDeliveryResult().get("abandoned").asBoolean()).isTrue();
            assertThat(d.getDeliveryResult().get("errorMessage").asString()).startsWith("Abandoned");
            assertThat(d.getDeliveryResult().has("attempts")).as("calls made are unknown").isFalse();
            verify(auditService).logEvent(eq(d.getId()), eq("FAILED"), any());
        }
        verify(repository).findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                eq(StaleDeliveryReaper.UNFINISHED), eq(NOW.minusMinutes(30)), any(Pageable.class));
    }

    @Test
    @DisplayName("a delivery finished or touched since it was listed is left alone")
    void skipsWhatChangedMeanwhile() {
        IntelligenceDelivery finished = delivery(IntelligenceDeliveryStatus.DELIVERED, NOW.minusHours(2));
        IntelligenceDelivery fresh = delivery(IntelligenceDeliveryStatus.EXECUTING, NOW.minusMinutes(1));
        candidates(finished, fresh);

        assertThat(reaper.reapStale(NOW)).isZero();

        assertThat(finished.getStatus()).isEqualTo(IntelligenceDeliveryStatus.DELIVERED);
        assertThat(fresh.getStatus()).isEqualTo(IntelligenceDeliveryStatus.EXECUTING);
        verify(repository, never()).save(any());
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("the sweep does nothing when disabled")
    void disabled() {
        properties.getDelivery().setStaleSweepEnabled(false);

        reaper.sweep();

        verifyNoInteractions(repository);
    }
}
