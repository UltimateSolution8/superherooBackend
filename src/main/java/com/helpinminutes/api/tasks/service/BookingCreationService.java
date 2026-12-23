package com.helpinminutes.api.tasks.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helpinminutes.api.errors.BadRequestException;
import com.helpinminutes.api.errors.ConflictException;
import com.helpinminutes.api.tasks.dto.CreateTaskRequest;
import com.helpinminutes.api.tasks.dto.CreateTaskResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BookingCreationService {
  private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
  private static final long MAX_EXACT_PAISE = 9_007_199_254_740_991L;

  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;
  private final TaskService tasks;
  private final long maxBudgetPaise;

  public BookingCreationService(JdbcTemplate jdbc, ObjectMapper mapper, TaskService tasks,
      @Value("${BOOKING_MAX_BUDGET_PAISE:9007199254740991}") long maxBudgetPaise) {
    if (maxBudgetPaise < 100 || maxBudgetPaise > MAX_EXACT_PAISE) {
      throw new IllegalArgumentException("BOOKING_MAX_BUDGET_PAISE is outside the supported range");
    }
    this.jdbc = jdbc;
    this.mapper = mapper;
    this.tasks = tasks;
    this.maxBudgetPaise = maxBudgetPaise;
  }

  @Transactional
  public CreateTaskResponse create(UUID buyerId, String key, CreateTaskRequest request) {
    if (key == null) return createNew(buyerId, request);
    if (!KEY.matcher(key).matches()) throw new BadRequestException("Invalid Idempotency-Key header");
    byte[] fingerprint = fingerprint(request);
    String fingerprintHex = HexFormat.of().formatHex(fingerprint);
    // A competing insert waits for the first transaction to commit or roll back.
    // At READ COMMITTED, the next query sees the committed task ID after conflict.
    // Encode/decode bytea as hex so inserts and reads work cleanly under both
    // extended and simple query modes (e.g. Supabase transaction pooler).
    int inserted = jdbc.update("""
        INSERT INTO booking_requests (buyer_id, request_key, fingerprint) VALUES (?, ?, decode(?, 'hex'))
        ON CONFLICT (buyer_id, request_key) DO NOTHING
        """, buyerId, key, fingerprintHex);
    if (inserted == 0) {
      return jdbc.queryForObject("""
          SELECT encode(fingerprint, 'hex') AS fingerprint_hex, task_id FROM booking_requests WHERE buyer_id = ? AND request_key = ?
          """, (rs, row) -> {
        String existingHex = rs.getString("fingerprint_hex");
        byte[] existing = existingHex == null ? new byte[0] : HexFormat.of().parseHex(existingHex);
        if (!MessageDigest.isEqual(fingerprint, existing)) {
          throw new ConflictException("Booking request key was already used for different details");
        }
        UUID taskId = rs.getObject("task_id", UUID.class);
        if (taskId == null) throw new ConflictException("The original booking is no longer available");
        return new CreateTaskResponse(taskId, List.of());
      }, buyerId, key);
    }
    var response = createNew(buyerId, request);
    jdbc.update("UPDATE booking_requests SET task_id = ? WHERE buyer_id = ? AND request_key = ?",
        response.taskId(), buyerId, key);
    return response;
  }

  private CreateTaskResponse createNew(UUID buyerId, CreateTaskRequest request) {
    if (request.budgetPaise() < 100 || request.budgetPaise() > maxBudgetPaise) {
      throw new BadRequestException("Booking price is outside the allowed range");
    }
    Instant now = Instant.now();
    CrewSchedulingPolicy.validate(1, request.scheduledAt(), now);
    if (request.scheduledAt() != null && request.scheduledAt().isAfter(now.plus(Duration.ofDays(7)))) {
      throw new BadRequestException("Tasks can be scheduled at most 7 days in advance");
    }
    var result = tasks.createTask(buyerId, request);
    return new CreateTaskResponse(result.taskId(), result.offeredTo());
  }

  private byte[] fingerprint(CreateTaskRequest request) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(request));
    } catch (NoSuchAlgorithmException | JsonProcessingException e) {
      throw new IllegalStateException("Could not hash booking request", e);
    }
  }
}
