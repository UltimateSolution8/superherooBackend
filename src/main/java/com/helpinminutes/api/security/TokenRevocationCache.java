package com.helpinminutes.api.security;

import com.helpinminutes.api.config.AppProperties;
import com.helpinminutes.api.users.model.UserEntity;
import com.helpinminutes.api.users.repo.UserRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * In-memory revocation watermark cache keyed by user ID.
 *
 * <p>Avoids adding a remote Redis or database lookup to every authenticated request
 * for active users. Revoked entries expire automatically once the maximum access
 * token TTL has elapsed; refresh tokens are permanently invalidated in PostgreSQL.
 */
@Component
public class TokenRevocationCache {
  private static final Logger log = LoggerFactory.getLogger(TokenRevocationCache.class);

  private final UserRepository users;
  private final long retentionSeconds;
  private final ConcurrentHashMap<UUID, Long> revokedAfterEpochSeconds = new ConcurrentHashMap<>();

  public TokenRevocationCache(UserRepository users, AppProperties props) {
    this.users = users;
    long accessTtl = props != null && props.jwt() != null ? props.jwt().accessTtlSeconds() : 900L;
    this.retentionSeconds = Math.max(accessTtl + 300L, Duration.ofMinutes(30).toSeconds());
  }

  @EventListener(ApplicationReadyEvent.class)
  public void warmFromDatabase() {
    try {
      Instant cutoff = Instant.now().minusSeconds(retentionSeconds);
      List<UserEntity> recentlyRevoked = users.findRecentlyRevoked(cutoff);
      for (UserEntity user : recentlyRevoked) {
        if (user.getId() != null && user.getTokenRevokedAt() != null) {
          revoke(user.getId(), user.getTokenRevokedAt());
        }
      }
      if (!recentlyRevoked.isEmpty()) {
        log.info("Loaded {} recent token revocation watermark(s)", recentlyRevoked.size());
      }
    } catch (Exception e) {
      log.warn("Could not warm token revocation cache on startup: {}", e.getMessage());
    }
  }

  public void revoke(UUID userId, Instant revokedAt) {
    if (userId == null || revokedAt == null) return;
    long watermark = revokedAt.getEpochSecond();
    revokedAfterEpochSeconds.merge(userId, watermark, Math::max);
    pruneExpired(Instant.now().getEpochSecond());
  }

  public boolean isRevoked(UUID userId, Instant tokenIssuedAt) {
    if (userId == null) return false;
    Long watermark = revokedAfterEpochSeconds.get(userId);
    if (watermark == null) return false;
    long nowEpoch = Instant.now().getEpochSecond();
    if (nowEpoch - watermark > retentionSeconds) {
      revokedAfterEpochSeconds.remove(userId, watermark);
      return false;
    }
    if (tokenIssuedAt == null) return true;
    return tokenIssuedAt.getEpochSecond() <= watermark;
  }

  private void pruneExpired(long nowEpoch) {
    if (revokedAfterEpochSeconds.size() < 256) return;
    revokedAfterEpochSeconds.entrySet().removeIf(entry -> nowEpoch - entry.getValue() > retentionSeconds);
  }
}
