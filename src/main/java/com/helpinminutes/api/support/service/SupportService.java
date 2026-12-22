package com.helpinminutes.api.support.service;

import com.helpinminutes.api.errors.BadRequestException;
import com.helpinminutes.api.errors.ForbiddenException;
import com.helpinminutes.api.errors.NotFoundException;
import com.helpinminutes.api.support.ai.SupportAiService;
import com.helpinminutes.api.support.dto.AddMessageRequest;
import com.helpinminutes.api.support.dto.AdminAssignTicketRequest;
import com.helpinminutes.api.support.dto.AdminTicketDetailResponse;
import com.helpinminutes.api.support.dto.AdminTicketResponse;
import com.helpinminutes.api.support.dto.AdminUpdateTicketStatusRequest;
import com.helpinminutes.api.support.dto.AiDraftResponse;
import com.helpinminutes.api.support.dto.CreateTicketRequest;
import com.helpinminutes.api.support.dto.SupportHandoffRequest;
import com.helpinminutes.api.support.dto.TicketDetailResponse;
import com.helpinminutes.api.support.dto.TicketMessageResponse;
import com.helpinminutes.api.support.dto.TicketResponse;
import com.helpinminutes.api.support.model.SupportAuthorType;
import com.helpinminutes.api.support.model.SupportMessageEntity;
import com.helpinminutes.api.support.model.SupportTicketCategory;
import com.helpinminutes.api.support.model.SupportTicketEntity;
import com.helpinminutes.api.support.model.SupportTicketPriority;
import com.helpinminutes.api.support.model.SupportTicketStatus;
import com.helpinminutes.api.support.repo.SupportMessageRepository;
import com.helpinminutes.api.support.repo.SupportTicketRepository;
import com.helpinminutes.api.tasks.model.TaskEntity;
import com.helpinminutes.api.tasks.repo.TaskRepository;
import com.helpinminutes.api.users.model.UserEntity;
import com.helpinminutes.api.users.model.UserRole;
import com.helpinminutes.api.users.repo.UserRepository;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SupportService {
  private final SupportTicketRepository tickets;
  private final SupportMessageRepository messages;
  private final UserRepository users;
  private final SupportAiService ai;
  private final TaskRepository tasks;

  public SupportService(
      SupportTicketRepository tickets,
      SupportMessageRepository messages,
      UserRepository users,
      SupportAiService ai,
      TaskRepository tasks) {
    this.tickets = tickets;
    this.messages = messages;
    this.users = users;
    this.ai = ai;
    this.tasks = tasks;
  }

  @Transactional
  public TicketDetailResponse createTicket(UUID userId, UserRole role, CreateTicketRequest req) {
    if (req.category() == SupportTicketCategory.ACCOUNT_DELETION) {
      users.findByIdForUpdate(userId).orElseThrow(() -> new NotFoundException("Account not found"));
      var existing = deletionRequest(userId);
      if (existing.isPresent()) return getMyTicket(userId, existing.get().id());
    }
    SupportTicketEntity t = new SupportTicketEntity();
    t.setCreatedByUserId(userId);
    t.setRole(role);
    t.setCategory(req.category());
    t.setSubject(trimOrNull(req.subject()));
    t.setRelatedTaskId(parseRelatedTaskId(req.relatedTaskId()));
    t.setLastMessageAt(Instant.now());
    t = tickets.save(t);

    SupportMessageEntity m = new SupportMessageEntity();
    m.setTicketId(t.getId());
    m.setAuthorType(SupportAuthorType.USER);
    m.setAuthorUserId(userId);
    m.setMessage(req.message().trim());
    m = messages.save(m);

    t.setLastMessageAt(m.getCreatedAt());
    applyEscalationRules(t, req.message());
    tickets.save(t);

    maybeAutoReply(t);
    return getMyTicket(userId, t.getId());
  }

  public record DeletionRequest(UUID id, Instant requestedAt) {}

  public Optional<DeletionRequest> deletionRequest(UUID userId) {
    return tickets.findFirstByCreatedByUserIdAndCategoryOrderByCreatedAtDesc(userId, SupportTicketCategory.ACCOUNT_DELETION)
        .map(ticket -> new DeletionRequest(ticket.getId(), ticket.getCreatedAt()));
  }

  public List<TicketResponse> listMyTickets(UUID userId) {
    return tickets.findByCreatedByUserIdOrderByLastMessageAtDesc(userId).stream()
        .map(SupportService::toTicketResponse)
        .toList();
  }

  public TicketDetailResponse getMyTicket(UUID userId, UUID ticketId) {
    SupportTicketEntity t = tickets.findById(ticketId).orElseThrow(() -> new NotFoundException("Ticket not found"));
    if (!t.getCreatedByUserId().equals(userId)) {
      throw new ForbiddenException("Not your ticket");
    }
    List<TicketMessageResponse> msgs = messages.findTop200ByTicketIdOrderByCreatedAtAsc(ticketId).stream()
        .map(SupportService::toMessageResponse)
        .toList();
    return toTicketDetailResponse(t, msgs);
  }

  @Transactional
  public TicketMessageResponse addMyMessage(UUID userId, UUID ticketId, AddMessageRequest req) {
    SupportTicketEntity t = tickets.findById(ticketId).orElseThrow(() -> new NotFoundException("Ticket not found"));
    if (!t.getCreatedByUserId().equals(userId)) {
      throw new ForbiddenException("Not your ticket");
    }
    if (t.getStatus() == SupportTicketStatus.CLOSED) {
      throw new BadRequestException("Ticket is closed");
    }

    SupportMessageEntity m = new SupportMessageEntity();
    m.setTicketId(ticketId);
    m.setAuthorType(SupportAuthorType.USER);
    m.setAuthorUserId(userId);
    m.setMessage(req.message().trim());
    m = messages.save(m);

    t.setLastMessageAt(m.getCreatedAt());
    if (t.getStatus() == SupportTicketStatus.RESOLVED) {
      t.setStatus(SupportTicketStatus.OPEN);
    }
    applyEscalationRules(t, req.message());
    tickets.save(t);

    maybeAutoReply(t);
    return toMessageResponse(m);
  }

  @Transactional
  public TicketDetailResponse handoffToAdmin(UUID userId, UUID ticketId, SupportHandoffRequest req) {
    SupportTicketEntity t = tickets.findById(ticketId).orElseThrow(() -> new NotFoundException("Ticket not found"));
    if (!t.getCreatedByUserId().equals(userId)) {
      throw new ForbiddenException("Not your ticket");
    }
    if (t.getStatus() == SupportTicketStatus.CLOSED) {
      throw new BadRequestException("Ticket is closed");
    }

    String reason = trimOrNull(req == null ? null : req.reason());
    String msg = reason == null
        ? "Conversation transferred to admin support."
        : "Conversation transferred to admin support: " + reason;

    SupportMessageEntity systemMsg = new SupportMessageEntity();
    systemMsg.setTicketId(ticketId);
    systemMsg.setAuthorType(SupportAuthorType.SYSTEM);
    systemMsg.setAuthorUserId(null);
    systemMsg.setMessage(msg);
    systemMsg = messages.save(systemMsg);

    t.setStatus(SupportTicketStatus.IN_PROGRESS);
    if (t.getPriority() == SupportTicketPriority.LOW) {
      t.setPriority(SupportTicketPriority.NORMAL);
    }
    t.setAssigneeUserId(null);
    t.setLastMessageAt(systemMsg.getCreatedAt());
    tickets.save(t);

    return getMyTicket(userId, ticketId);
  }

  private void applyEscalationRules(SupportTicketEntity ticket, String message) {
    String text = message == null ? "" : message.toLowerCase(Locale.ROOT);
    boolean accountDeletion = ticket.getCategory() == SupportTicketCategory.ACCOUNT_DELETION;
    boolean safety = ticket.getCategory() == SupportTicketCategory.SAFETY;
    boolean risky = text.contains("sos") || text.contains("emergency") || text.contains("unsafe")
        || text.contains("threat") || text.contains("harass");
    if (accountDeletion || safety || risky) {
      ticket.setPriority(SupportTicketPriority.HIGH);
      ticket.setStatus(SupportTicketStatus.IN_PROGRESS);
      SupportMessageEntity systemMsg = new SupportMessageEntity();
      systemMsg.setTicketId(ticket.getId());
      systemMsg.setAuthorType(SupportAuthorType.SYSTEM);
      systemMsg.setAuthorUserId(null);
      systemMsg.setMessage(accountDeletion
          ? "Account deletion request routed directly to admin support. No AI auto-reply will be sent."
          : "Auto-escalated to human support due to safety/emergency signal.");
      messages.save(systemMsg);
      ticket.setLastMessageAt(systemMsg.getCreatedAt());
    }
  }

  private void maybeAutoReply(SupportTicketEntity ticket) {
    if (ticket.getCategory() == SupportTicketCategory.ACCOUNT_DELETION
        || ticket.getStatus() != SupportTicketStatus.OPEN) {
      return;
    }
    String enabled = System.getenv("SUPPORT_AI_AUTOREPLY");
    if (enabled == null || !"true".equalsIgnoreCase(enabled)) {
      return;
    }
    try {
      List<SupportMessageEntity> msgs = buildAiContextMessages(ticket,
          messages.findTop200ByTicketIdOrderByCreatedAtAsc(ticket.getId()));
      if (!msgs.isEmpty() && msgs.get(msgs.size() - 1).getAuthorType() != SupportAuthorType.USER) {
        return;
      }
      AiDraftResponse draft = ai.draftReply(ticket, msgs);
      if (!draft.enabled() || draft.draft() == null || draft.draft().isBlank()) {
        return;
      }
      SupportMessageEntity aiMsg = new SupportMessageEntity();
      aiMsg.setTicketId(ticket.getId());
      aiMsg.setAuthorType(SupportAuthorType.AI);
      aiMsg.setAuthorUserId(null);
      aiMsg.setMessage(draft.draft());
      messages.save(aiMsg);

      ticket.setLastMessageAt(aiMsg.getCreatedAt());
      tickets.save(ticket);
    } catch (Exception e) {
      // best-effort AI reply; never block the user
    }
  }

  private List<SupportMessageEntity> buildAiContextMessages(
      SupportTicketEntity ticket,
      List<SupportMessageEntity> msgs) {
    if (ticket.getRelatedTaskId() == null) return msgs;
    TaskEntity task = tasks.findById(ticket.getRelatedTaskId()).orElse(null);
    if (task == null) return msgs;
    SupportMessageEntity ctx = new SupportMessageEntity();
    ctx.setTicketId(ticket.getId());
    ctx.setAuthorType(SupportAuthorType.SYSTEM);
    String context = "Task context: title=" + safe(task.getTitle()) +
        ", status=" + safe(task.getStatus()) +
        ", urgency=" + safe(task.getUrgency()) +
        ", budgetPaise=" + task.getBudgetPaise() +
        ", buyerId=" + task.getBuyerId() +
        ", helperId=" + task.getAssignedHelperId();
    ctx.setMessage(context);
    List<SupportMessageEntity> combined = new java.util.ArrayList<>(msgs);
    combined.add(ctx);
    return combined;
  }

  private static String safe(Object v) {
    return v == null ? "-" : String.valueOf(v);
  }

  private static UUID parseRelatedTaskId(String raw) {
    if (raw == null) return null;
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) return null;
    try {
      return UUID.fromString(trimmed);
    } catch (IllegalArgumentException ex) {
      return null;
    }
  }

  public List<AdminTicketResponse> listAdminTickets(SupportTicketStatus status) {
    List<SupportTicketEntity> list = status == null
        ? tickets.findTop50ByOrderByLastMessageAtDesc()
        : tickets.findTop50ByStatusOrderByLastMessageAtDesc(status);

    Set<UUID> userIds = list.stream().map(SupportTicketEntity::getCreatedByUserId).collect(Collectors.toSet());
    Map<UUID, UserEntity> byId = new HashMap<>();
    users.findAllById(userIds).forEach(u -> byId.put(u.getId(), u));

    return list.stream().map(t -> toAdminTicketResponse(t, byId.get(t.getCreatedByUserId()))).toList();
  }

  public AdminTicketDetailResponse getAdminTicket(UUID ticketId) {
    SupportTicketEntity t = tickets.findById(ticketId).orElseThrow(() -> new NotFoundException("Ticket not found"));
    UserEntity u = users.findById(t.getCreatedByUserId()).orElse(null);
    List<TicketMessageResponse> msgs = messages.findTop200ByTicketIdOrderByCreatedAtAsc(ticketId).stream()
        .map(SupportService::toMessageResponse)
        .toList();
    return toAdminTicketDetailResponse(t, u, msgs);
  }

  @Transactional
  public void adminAssign(UUID ticketId, AdminAssignTicketRequest req) {
    SupportTicketEntity t = tickets.findById(ticketId).orElseThrow(() -> new NotFoundException("Ticket not found"));
    t.setAssigneeUserId(req.assigneeUserId());
    tickets.save(t);
  }

  @Transactional
  public void adminUpdateStatus(UUID ticketId, AdminUpdateTicketStatusRequest req) {
    SupportTicketEntity t = tickets.findById(ticketId).orElseThrow(() -> new NotFoundException("Ticket not found"));
    t.setStatus(req.status());
    tickets.save(t);
  }

  @Transactional
  public TicketMessageResponse adminAddMessage(UUID adminId, UUID ticketId, AddMessageRequest req) {
    SupportTicketEntity t = tickets.findById(ticketId).orElseThrow(() -> new NotFoundException("Ticket not found"));

    SupportMessageEntity m = new SupportMessageEntity();
    m.setTicketId(ticketId);
    m.setAuthorType(SupportAuthorType.ADMIN);
    m.setAuthorUserId(adminId);
    m.setMessage(req.message().trim());
    m = messages.save(m);

    t.setLastMessageAt(m.getCreatedAt());
    if (t.getStatus() == SupportTicketStatus.OPEN) {
      t.setStatus(SupportTicketStatus.IN_PROGRESS);
    }
    tickets.save(t);

    return toMessageResponse(m);
  }

  public AiDraftResponse adminAiDraft(UUID ticketId) {
    SupportTicketEntity t = tickets.findById(ticketId).orElseThrow(() -> new NotFoundException("Ticket not found"));
    List<SupportMessageEntity> msgs = messages.findTop200ByTicketIdOrderByCreatedAtAsc(ticketId);
    return ai.draftReply(t, msgs);
  }

  private static TicketResponse toTicketResponse(SupportTicketEntity t) {
    return new TicketResponse(
        t.getId(),
        t.getCategory().name(),
        t.getSubject(),
        t.getStatus().name(),
        t.getPriority().name(),
        t.getRelatedTaskId(),
        t.getLastMessageAt(),
        t.getCreatedAt(),
        t.getUpdatedAt()
    );
  }

  private static TicketDetailResponse toTicketDetailResponse(SupportTicketEntity t, List<TicketMessageResponse> msgs) {
    return new TicketDetailResponse(
        t.getId(),
        t.getCategory().name(),
        t.getSubject(),
        t.getStatus().name(),
        t.getPriority().name(),
        t.getRelatedTaskId(),
        t.getLastMessageAt(),
        t.getCreatedAt(),
        t.getUpdatedAt(),
        msgs
    );
  }

  private static TicketMessageResponse toMessageResponse(SupportMessageEntity m) {
    return new TicketMessageResponse(
        m.getId(),
        m.getAuthorType().name(),
        m.getAuthorUserId(),
        m.getMessage(),
        m.getCreatedAt()
    );
  }

  private static AdminTicketResponse toAdminTicketResponse(SupportTicketEntity t, UserEntity u) {
    String phone = u == null ? null : u.getPhone();
    return new AdminTicketResponse(
        t.getId(),
        t.getCreatedByUserId(),
        t.getRole().name(),
        phone,
        t.getCategory().name(),
        t.getSubject(),
        t.getStatus().name(),
        t.getPriority().name(),
        t.getRelatedTaskId(),
        t.getAssigneeUserId(),
        t.getLastMessageAt(),
        t.getCreatedAt(),
        t.getUpdatedAt()
    );
  }

  private static AdminTicketDetailResponse toAdminTicketDetailResponse(
      SupportTicketEntity t,
      UserEntity u,
      List<TicketMessageResponse> msgs) {
    String phone = u == null ? null : u.getPhone();
    return new AdminTicketDetailResponse(
        t.getId(),
        t.getCreatedByUserId(),
        t.getRole().name(),
        phone,
        t.getCategory().name(),
        t.getSubject(),
        t.getStatus().name(),
        t.getPriority().name(),
        t.getRelatedTaskId(),
        t.getAssigneeUserId(),
        t.getLastMessageAt(),
        t.getCreatedAt(),
        t.getUpdatedAt(),
        msgs
    );
  }

  private static String trimOrNull(String s) {
    if (s == null) return null;
    String t = s.trim();
    return t.isEmpty() ? null : t;
  }
}
