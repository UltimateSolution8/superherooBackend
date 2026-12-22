package com.helpinminutes.api.helpers.repo;

import com.helpinminutes.api.helpers.model.HelperKycStatus;
import com.helpinminutes.api.helpers.model.HelperProfileEntity;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface HelperProfileRepository extends JpaRepository<HelperProfileEntity, UUID> {
  List<HelperProfileEntity> findAllByKycStatusOrderByCreatedAtAsc(HelperKycStatus kycStatus);

  /**
   * Fetches only the profiles for a known set of helpers. Reporting used to call
   * {@code findAll()} and then index the result by user id, loading every profile
   * in the system to look up a page of them.
   */
  List<HelperProfileEntity> findAllByUserIdIn(java.util.Collection<UUID> userIds);

  @Query("""
      select h.userId from HelperProfileEntity h, UserEntity u
      where h.userId = u.id and h.userId in :ids
        and h.kycStatus = com.helpinminutes.api.helpers.model.HelperKycStatus.APPROVED
        and u.role = com.helpinminutes.api.users.model.UserRole.HELPER
        and u.status = com.helpinminutes.api.users.model.UserStatus.ACTIVE
        and (u.email is null or u.email = '' or u.emailVerified = true)
      """)
  List<UUID> findOfferEligibleIds(@Param("ids") java.util.Collection<UUID> userIds);

  long countByKycStatus(HelperKycStatus kycStatus);
}
