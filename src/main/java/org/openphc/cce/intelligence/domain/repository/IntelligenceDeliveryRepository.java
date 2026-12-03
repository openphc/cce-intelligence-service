package org.openphc.cce.intelligence.domain.repository;

import org.openphc.cce.intelligence.domain.entity.IntelligenceDelivery;
import org.openphc.cce.intelligence.domain.enums.IntelligenceDeliveryStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface IntelligenceDeliveryRepository extends JpaRepository<IntelligenceDelivery, UUID>, JpaSpecificationExecutor<IntelligenceDelivery> {

    boolean existsByIntelligenceEventIdAndDestinationAdaptorMappingId(UUID intelligenceEventId, UUID destinationAdaptorMappingId);

    List<IntelligenceDelivery> findByIntelligenceEventId(UUID intelligenceEventId);

    Page<IntelligenceDelivery> findByStatus(IntelligenceDeliveryStatus status, Pageable pageable);

    Page<IntelligenceDelivery> findBySubject(String subject, Pageable pageable);

    boolean existsByDestinationAdaptorMappingIdAndStatusIn(UUID destinationAdaptorMappingId, List<IntelligenceDeliveryStatus> statuses);

    /** Deliveries in one of {@code statuses} not touched since {@code cutoff}, oldest first. */
    List<IntelligenceDelivery> findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            Collection<IntelligenceDeliveryStatus> statuses, OffsetDateTime cutoff, Pageable pageable);

    /**
     * Loads a delivery and locks its row until the transaction ends. The stale sweep (on several
     * replicas) and the dispatcher recording an outcome use it, so they never overwrite each other.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from IntelligenceDelivery d where d.id = :id")
    Optional<IntelligenceDelivery> findByIdForUpdate(@Param("id") UUID id);
}
