package com.helpinminutes.api.tasks.repo;

import com.helpinminutes.api.tasks.model.TaskEntity;
import com.helpinminutes.api.tasks.model.TaskStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;

public interface TaskRepository extends JpaRepository<TaskEntity, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from TaskEntity t where t.id = :taskId")
    Optional<TaskEntity> findByIdForUpdate(@Param("taskId") UUID taskId);
    Optional<TaskEntity> findByIdAndBuyerId(UUID id, UUID buyerId);

    java.util.List<TaskEntity> findTop100ByOrderByCreatedAtDesc();

    java.util.List<TaskEntity> findTop100ByStatusOrderByCreatedAtDesc(TaskStatus status);

    org.springframework.data.domain.Page<TaskEntity> findByStatus(TaskStatus status, Pageable pageable);

    @Query("""
            select t from TaskEntity t
            where t.status = :status
              and t.assignedHelperId is null
              and t.buyerId <> :helperId
              and (t.scheduledAt is null or t.scheduledAt <= :now)
              and not exists (
                select 1 from TaskOfferEntity o where o.taskId = t.id and o.helperId = :helperId
                  and (o.status <> com.helpinminutes.api.tasks.model.TaskOfferStatus.OFFERED
                    or o.expiresAt <= :now)
              )
              and t.lat between :minLat and :maxLat
              and t.lng between :minLng and :maxLng
            order by t.createdAt desc
            """)
    java.util.List<TaskEntity> findAvailableInBounds(
            @Param("status") TaskStatus status,
            @Param("helperId") UUID helperId,
            @Param("now") Instant now,
            @Param("minLat") double minLat,
            @Param("maxLat") double maxLat,
            @Param("minLng") double minLng,
            @Param("maxLng") double maxLng,
            Pageable pageable);

    java.util.List<TaskEntity> findTop50ByStatusAndCreatedAtAfterOrderByCreatedAtDesc(TaskStatus status,
            Instant createdAt);

    java.util.List<TaskEntity> findTop50ByBuyerIdOrderByCreatedAtDesc(UUID buyerId);

    java.util.List<TaskEntity> findTop50ByAssignedHelperIdOrderByCreatedAtDesc(UUID helperId);

    org.springframework.data.domain.Page<TaskEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);

    org.springframework.data.domain.Page<TaskEntity> findByStatusOrderByCreatedAtDesc(TaskStatus status, Pageable pageable);

    long countByStatus(TaskStatus status);

    long countByAssignedHelperIdAndStatus(UUID helperId, TaskStatus status);

    long countByBuyerIdAndStatus(UUID buyerId, TaskStatus status);

    boolean existsByAssignedHelperIdAndStatusIn(UUID helperId, Collection<TaskStatus> statuses);

    boolean existsByBuyerIdAndStatusIn(UUID buyerId, Collection<TaskStatus> statuses);

    boolean existsByAssignedHelperIdAndStatusInAndIdNot(UUID helperId, Collection<TaskStatus> statuses, UUID excludeTaskId);

    @Query("""
            select distinct t.assignedHelperId from TaskEntity t
            where t.assignedHelperId in :helperIds
              and t.status in :statuses
            """)
    java.util.List<UUID> findAssignedHelperIdsWithStatuses(
            @Param("helperIds") Collection<UUID> helperIds,
            @Param("statuses") Collection<TaskStatus> statuses);

    /**
     * Tasks that have been SEARCHING since before {@code cutoff}.
     *
     * <p>Keyed off {@code searchingStartedAt}, not {@code createdAt}: a booking
     * released from ADMIN_REVIEW two hours after creation was instantly past a
     * created_at-based cutoff and got cancelled on the next cleanup tick.
     * {@code coalesce} covers rows written before V61 backfilled the column.
     */
    @Query("""
            select t from TaskEntity t
            where t.status = :status
              and t.assignedHelperId is null
              and coalesce(t.searchingStartedAt, t.scheduledAt, t.createdAt) <= :cutoff
            order by coalesce(t.searchingStartedAt, t.scheduledAt, t.createdAt) asc
            """)
    java.util.List<TaskEntity> findTimedOutSearchingTasks(
            @Param("status") TaskStatus status,
            @Param("cutoff") Instant cutoff,
            Pageable pageable);

    @Query("select avg(t.buyerRating) from TaskEntity t where t.assignedHelperId = :helperId and t.buyerRating is not null")
    Double avgBuyerRatingForHelper(@Param("helperId") UUID helperId);

    @Query("select avg(t.helperRating) from TaskEntity t where t.buyerId = :buyerId and t.helperRating is not null")
    Double avgHelperRatingForBuyer(@Param("buyerId") UUID buyerId);

    @Query("""
            select t.assignedHelperId, count(t), avg(t.buyerRating)
            from TaskEntity t
            where t.assignedHelperId in :helperIds
              and t.status = :status
            group by t.assignedHelperId
            """)
    java.util.List<Object[]> findHelperStats(
            @Param("helperIds") Collection<UUID> helperIds,
            @Param("status") TaskStatus status);

    @Query("""
            select t.buyerId, count(t), avg(t.helperRating)
            from TaskEntity t
            where t.buyerId in :buyerIds
              and t.status = :status
            group by t.buyerId
            """)
    java.util.List<Object[]> findBuyerStats(
            @Param("buyerIds") Collection<UUID> buyerIds,
            @Param("status") TaskStatus status);

    java.util.List<TaskEntity> findTop100ByStatusAndUpdatedAtBefore(TaskStatus status, Instant updatedAt);

    java.util.List<TaskEntity> findTop100ByStatusAndCreatedAtBefore(TaskStatus status, Instant createdAt);

    @Query("select coalesce(sum(t.budgetPaise), 0) from TaskEntity t where t.status = :status")
    long sumBudgetPaiseByStatus(@Param("status") TaskStatus status);

    java.util.List<TaskEntity> findTop50ByStatusAndScheduledAtBeforeAndAssignedHelperIdIsNullOrderByScheduledAtAsc(
            TaskStatus status,
            Instant scheduledAt);

    @Modifying
    @Query("update TaskEntity t set t.assignedHelperId = :helperId, t.status = :newStatus "
            + "where t.id = :taskId and t.assignedHelperId is null and t.status = :expectedStatus")
    int assignIfUnassigned(
            @Param("taskId") UUID taskId,
            @Param("helperId") UUID helperId,
            @Param("expectedStatus") TaskStatus expectedStatus,
            @Param("newStatus") TaskStatus newStatus);

    java.util.List<TaskEntity> findByRecurringTaskIdAndStatus(UUID recurringTaskId, TaskStatus status);

    java.util.List<TaskEntity> findByRecurringTaskId(UUID recurringTaskId);

    java.util.List<TaskEntity> findAllByCreatedAtBetween(Instant start, Instant end);
}
