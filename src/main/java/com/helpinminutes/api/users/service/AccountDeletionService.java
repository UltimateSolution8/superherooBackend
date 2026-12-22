package com.helpinminutes.api.users.service;

import com.helpinminutes.api.auth.repo.RefreshTokenRepository;
import com.helpinminutes.api.errors.ConflictException;
import com.helpinminutes.api.errors.ForbiddenException;
import com.helpinminutes.api.errors.NotFoundException;
import com.helpinminutes.api.helpers.presence.HelperPresenceService;
import com.helpinminutes.api.helpers.repo.HelperProfileRepository;
import com.helpinminutes.api.notifications.repo.PushTokenRepository;
import com.helpinminutes.api.realtime.RealtimePublisher;
import com.helpinminutes.api.security.TokenRevocationCache;
import com.helpinminutes.api.storage.SupabaseStorageService;
import com.helpinminutes.api.tasks.model.TaskStatus;
import com.helpinminutes.api.tasks.repo.RecurringTaskRepository;
import com.helpinminutes.api.tasks.repo.TaskRepository;
import com.helpinminutes.api.users.model.UserEntity;
import com.helpinminutes.api.users.model.UserRole;
import com.helpinminutes.api.users.model.UserStatus;
import com.helpinminutes.api.users.repo.SavedAddressRepository;
import com.helpinminutes.api.users.repo.UserRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Self-service account deletion (Apple App Store Guideline 5.1.1(v)).
 *
 * <p>Scrubs personally identifiable profile and KYC fields, removes addresses, push
 * tokens and recurring schedules, revokes all active refresh and access sessions,
 * and disconnects active sockets. Anonymized task, payment, and ledger rows remain
 * intact to preserve foreign-key integrity and legal/tax audit trails.
 */
@Service
public class AccountDeletionService {
  private static final Logger log = LoggerFactory.getLogger(AccountDeletionService.class);

  private static final Set<UserRole> PROTECTED_STAFF_ROLES = EnumSet.of(
      UserRole.ADMIN, UserRole.ADMIN_READONLY, UserRole.KYC, UserRole.SUPPORT);

  private static final Set<TaskStatus> ACTIVE_BUYER_STATUSES = EnumSet.of(
      TaskStatus.AI_PENDING,
      TaskStatus.AI_APPROVED,
      TaskStatus.ADMIN_REVIEW,
      TaskStatus.ADMIN_APPROVED,
      TaskStatus.PAYMENT_PENDING,
      TaskStatus.SCHEDULED_PENDING,
      TaskStatus.SEARCHING,
      TaskStatus.ASSIGNED,
      TaskStatus.ARRIVED,
      TaskStatus.STARTED);

  private static final Set<TaskStatus> ACTIVE_HELPER_STATUSES = EnumSet.of(
      TaskStatus.ASSIGNED,
      TaskStatus.ARRIVED,
      TaskStatus.STARTED);

  public record DeleteAccountResponse(boolean deleted, Instant deletedAt, boolean revokedSessions) {}

  private final UserRepository users;
  private final HelperProfileRepository helperProfiles;
  private final TaskRepository tasks;
  private final RecurringTaskRepository recurringTasks;
  private final SavedAddressRepository savedAddresses;
  private final PushTokenRepository pushTokens;
  private final RefreshTokenRepository refreshTokens;
  private final HelperPresenceService helperPresence;
  private final TokenRevocationCache revocationCache;
  private final RealtimePublisher realtime;
  private final SupabaseStorageService storage;

  public AccountDeletionService(
      UserRepository users,
      HelperProfileRepository helperProfiles,
      TaskRepository tasks,
      RecurringTaskRepository recurringTasks,
      SavedAddressRepository savedAddresses,
      PushTokenRepository pushTokens,
      RefreshTokenRepository refreshTokens,
      HelperPresenceService helperPresence,
      TokenRevocationCache revocationCache,
      RealtimePublisher realtime,
      SupabaseStorageService storage) {
    this.users = users;
    this.helperProfiles = helperProfiles;
    this.tasks = tasks;
    this.recurringTasks = recurringTasks;
    this.savedAddresses = savedAddresses;
    this.pushTokens = pushTokens;
    this.refreshTokens = refreshTokens;
    this.helperPresence = helperPresence;
    this.revocationCache = revocationCache;
    this.realtime = realtime;
    this.storage = storage;
  }

  @Transactional
  public DeleteAccountResponse deleteSelf(UUID userId) {
    UserEntity user = users.findByIdForUpdate(userId)
        .orElseThrow(() -> new NotFoundException("Account not found"));

    if (PROTECTED_STAFF_ROLES.contains(user.getRole())) {
      throw new ForbiddenException("Staff accounts must be managed by an administrator");
    }

    if (user.getDeletedAt() != null) {
      Instant existingAt = user.getDeletedAt();
      revocationCache.revoke(userId, user.getTokenRevokedAt() != null ? user.getTokenRevokedAt() : existingAt);
      return new DeleteAccountResponse(true, existingAt, true);
    }

    if (tasks.existsByBuyerIdAndStatusIn(userId, ACTIVE_BUYER_STATUSES)) {
      throw new ConflictException("Complete or cancel active bookings before deleting your account.");
    }
    if (tasks.existsByAssignedHelperIdAndStatusIn(userId, ACTIVE_HELPER_STATUSES)) {
      throw new ConflictException("Complete or cancel assigned jobs before deleting your account.");
    }

    Instant now = Instant.now();
    List<String> storageUrlsToDelete = new ArrayList<>();
    addIfPresent(storageUrlsToDelete, user.getProfileImageUrl());

    // Scrub PII on users row while keeping the UUID for task/payment/ledger FKs.
    user.setStatus(UserStatus.BLOCKED);
    user.setPhone(null);
    user.setEmail(null);
    user.setEmailVerified(false);
    user.setPasswordHash(null);
    user.setDisplayName("Deleted user");
    user.setProfileImageUrl(null);
    user.setDob(null);
    user.setBloodGroup(null);
    user.setGender(null);
    user.setBulkCsvEnabled(false);
    user.setDeletedAt(now);
    user.setTokenRevokedAt(now);
    users.save(user);

    helperProfiles.findById(userId).ifPresent(profile -> {
      addIfPresent(storageUrlsToDelete, profile.getKycDocFrontUrl());
      addIfPresent(storageUrlsToDelete, profile.getKycDocBackUrl());
      addIfPresent(storageUrlsToDelete, profile.getKycSelfieUrl());
      profile.setKycFullName(null);
      profile.setKycIdNumber(null);
      profile.setKycDocFrontUrl(null);
      profile.setKycDocBackUrl(null);
      profile.setKycSelfieUrl(null);
      profile.setKycRejectionReason(null);
      helperProfiles.save(profile);
    });

    savedAddresses.deleteByUserId(userId);
    pushTokens.deleteByUserId(userId);
    recurringTasks.deleteAllByBuyerId(userId);
    refreshTokens.revokeAllByUserId(userId, now);

    realtime.publish(
        "USER_REVOKED",
        Map.of(
            "userId", userId.toString(),
            "revokedAtEpochSec", now.getEpochSecond()));

    Runnable postCommit = () -> {
      revocationCache.revoke(userId, now);
      if (user.getRole() == UserRole.HELPER) {
        try {
          helperPresence.setOffline(userId);
        } catch (Exception e) {
          log.warn("Could not mark deleted helper offline user={}: {}", userId, e.getMessage());
        }
      }
      for (String url : storageUrlsToDelete) {
        storage.deleteByPublicUrl(url);
      }
      log.info("Self-service account deletion completed user={} role={}", userId, user.getRole());
    };

    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          postCommit.run();
        }
      });
    } else {
      postCommit.run();
    }

    return new DeleteAccountResponse(true, now, true);
  }

  private static void addIfPresent(List<String> target, String value) {
    if (value != null && !value.isBlank()) {
      target.add(value.trim());
    }
  }
}
