package com.helpinminutes.api.users.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.helpinminutes.api.auth.repo.RefreshTokenRepository;
import com.helpinminutes.api.config.AppProperties;
import com.helpinminutes.api.errors.ConflictException;
import com.helpinminutes.api.errors.ForbiddenException;
import com.helpinminutes.api.helpers.model.HelperProfileEntity;
import com.helpinminutes.api.helpers.presence.HelperPresenceService;
import com.helpinminutes.api.helpers.repo.HelperProfileRepository;
import com.helpinminutes.api.notifications.repo.PushTokenRepository;
import com.helpinminutes.api.realtime.RealtimePublisher;
import com.helpinminutes.api.security.TokenRevocationCache;
import com.helpinminutes.api.storage.SupabaseStorageService;
import com.helpinminutes.api.tasks.repo.RecurringTaskRepository;
import com.helpinminutes.api.tasks.repo.TaskRepository;
import com.helpinminutes.api.users.model.UserEntity;
import com.helpinminutes.api.users.model.UserRole;
import com.helpinminutes.api.users.model.UserStatus;
import com.helpinminutes.api.users.repo.SavedAddressRepository;
import com.helpinminutes.api.users.repo.UserRepository;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AccountDeletionServiceTest {
  private UserRepository users;
  private HelperProfileRepository helperProfiles;
  private TaskRepository tasks;
  private RecurringTaskRepository recurringTasks;
  private SavedAddressRepository savedAddresses;
  private PushTokenRepository pushTokens;
  private RefreshTokenRepository refreshTokens;
  private HelperPresenceService helperPresence;
  private TokenRevocationCache revocationCache;
  private RealtimePublisher realtime;
  private SupabaseStorageService storage;
  private AccountDeletionService service;

  @BeforeEach
  void setUp() {
    users = mock(UserRepository.class);
    helperProfiles = mock(HelperProfileRepository.class);
    tasks = mock(TaskRepository.class);
    recurringTasks = mock(RecurringTaskRepository.class);
    savedAddresses = mock(SavedAddressRepository.class);
    pushTokens = mock(PushTokenRepository.class);
    refreshTokens = mock(RefreshTokenRepository.class);
    helperPresence = mock(HelperPresenceService.class);
    revocationCache = new TokenRevocationCache(
        users,
        new AppProperties(
            "test",
            new AppProperties.Jwt("access-secret-1234567890123456789012", "refresh-secret-123456789012345678901", 900, 2592000),
            new AppProperties.Otp(300),
            null,
            null,
            null));
    realtime = mock(RealtimePublisher.class);
    storage = mock(SupabaseStorageService.class);
    service = new AccountDeletionService(
        users,
        helperProfiles,
        tasks,
        recurringTasks,
        savedAddresses,
        pushTokens,
        refreshTokens,
        helperPresence,
        revocationCache,
        realtime,
        storage);
  }

  @Test
  void deletesBuyerScrubsPiiRevokesSessionsAndCleansStorage() {
    UUID userId = UUID.randomUUID();
    UserEntity user = new UserEntity();
    user.setId(userId);
    user.setRole(UserRole.BUYER);
    user.setStatus(UserStatus.ACTIVE);
    user.setPhone("9876543210");
    user.setEmail("buyer@example.com");
    user.setEmailVerified(true);
    user.setDisplayName("Real Buyer");
    user.setPasswordHash("hashed");
    user.setProfileImageUrl("https://cdn.example.com/storage/v1/object/public/b/profile.jpg");
    user.setDob("1995-01-01");
    user.setBloodGroup("O+");
    user.setGender("F");

    when(users.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
    when(tasks.existsByBuyerIdAndStatusIn(eq(userId), any())).thenReturn(false);
    when(tasks.existsByAssignedHelperIdAndStatusIn(eq(userId), any())).thenReturn(false);
    when(helperProfiles.findById(userId)).thenReturn(Optional.empty());

    var res = service.deleteSelf(userId);

    assertTrue(res.deleted());
    assertTrue(res.revokedSessions());
    assertEquals(UserStatus.BLOCKED, user.getStatus());
    assertNull(user.getPhone());
    assertNull(user.getEmail());
    assertNull(user.getPasswordHash());
    assertNull(user.getProfileImageUrl());
    assertNull(user.getDob());
    assertNull(user.getBloodGroup());
    assertNull(user.getGender());
    assertFalse(user.isEmailVerified());
    assertEquals("Deleted user", user.getDisplayName());
    assertTrue(revocationCache.isRevoked(userId, res.deletedAt()));

    verify(savedAddresses).deleteByUserId(userId);
    verify(pushTokens).deleteByUserId(userId);
    verify(recurringTasks).deleteAllByBuyerId(userId);
    verify(refreshTokens).revokeAllByUserId(eq(userId), any(Instant.class));
    verify(storage).deleteByPublicUrl("https://cdn.example.com/storage/v1/object/public/b/profile.jpg");

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
    verify(realtime).publish(eq("USER_REVOKED"), payloadCaptor.capture());
    assertEquals(userId.toString(), payloadCaptor.getValue().get("userId"));
  }

  @Test
  void deletesHelperScrubsKycAndMarksOffline() {
    UUID helperId = UUID.randomUUID();
    UserEntity helper = new UserEntity();
    helper.setId(helperId);
    helper.setRole(UserRole.HELPER);
    helper.setStatus(UserStatus.ACTIVE);
    helper.setPhone("9876543211");

    HelperProfileEntity profile = new HelperProfileEntity();
    profile.setUserId(helperId);
    profile.setKycFullName("Partner Name");
    profile.setKycIdNumber("123456789012");
    profile.setKycDocFrontUrl("https://cdn.example.com/front.jpg");
    profile.setKycDocBackUrl("https://cdn.example.com/back.jpg");
    profile.setKycSelfieUrl("https://cdn.example.com/selfie.jpg");

    when(users.findByIdForUpdate(helperId)).thenReturn(Optional.of(helper));
    when(tasks.existsByBuyerIdAndStatusIn(eq(helperId), any())).thenReturn(false);
    when(tasks.existsByAssignedHelperIdAndStatusIn(eq(helperId), any())).thenReturn(false);
    when(helperProfiles.findById(helperId)).thenReturn(Optional.of(profile));

    service.deleteSelf(helperId);

    assertNull(profile.getKycFullName());
    assertNull(profile.getKycIdNumber());
    assertNull(profile.getKycDocFrontUrl());
    assertNull(profile.getKycDocBackUrl());
    assertNull(profile.getKycSelfieUrl());
    verify(helperPresence).setOffline(helperId);
    verify(storage).deleteByPublicUrl("https://cdn.example.com/front.jpg");
    verify(storage).deleteByPublicUrl("https://cdn.example.com/back.jpg");
    verify(storage).deleteByPublicUrl("https://cdn.example.com/selfie.jpg");
  }

  @Test
  void blocksDeletionWhenBuyerHasActiveTask() {
    UUID userId = UUID.randomUUID();
    UserEntity user = new UserEntity();
    user.setId(userId);
    user.setRole(UserRole.BUYER);
    user.setStatus(UserStatus.ACTIVE);

    when(users.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
    when(tasks.existsByBuyerIdAndStatusIn(eq(userId), any())).thenReturn(true);

    assertThrows(ConflictException.class, () -> service.deleteSelf(userId));
    verify(users, never()).save(any());
    verify(refreshTokens, never()).revokeAllByUserId(any(), any());
  }

  @Test
  void blocksDeletionForStaffRoles() {
    UUID adminId = UUID.randomUUID();
    UserEntity admin = new UserEntity();
    admin.setId(adminId);
    admin.setRole(UserRole.ADMIN);
    admin.setStatus(UserStatus.ACTIVE);

    when(users.findByIdForUpdate(adminId)).thenReturn(Optional.of(admin));

    assertThrows(ForbiddenException.class, () -> service.deleteSelf(adminId));
    verify(users, never()).save(any());
  }

  @Test
  void tokenRevocationCacheBlocksOnlyOlderTokens() {
    UUID userId = UUID.randomUUID();
    Instant revokedAt = Instant.now();
    revocationCache.revoke(userId, revokedAt);

    assertTrue(revocationCache.isRevoked(userId, revokedAt.minusSeconds(10)));
    assertTrue(revocationCache.isRevoked(userId, revokedAt));
    assertFalse(revocationCache.isRevoked(userId, revokedAt.plusSeconds(5)));
    assertFalse(revocationCache.isRevoked(UUID.randomUUID(), revokedAt.minusSeconds(10)));
  }
}
