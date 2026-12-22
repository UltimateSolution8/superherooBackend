package com.helpinminutes.api.support.controller;

import com.helpinminutes.api.security.UserPrincipal;
import com.helpinminutes.api.support.dto.AddMessageRequest;
import com.helpinminutes.api.support.dto.CreateTicketRequest;
import com.helpinminutes.api.support.dto.SupportHandoffRequest;
import com.helpinminutes.api.support.dto.TicketDetailResponse;
import com.helpinminutes.api.support.dto.TicketMessageResponse;
import com.helpinminutes.api.support.dto.TicketResponse;
import com.helpinminutes.api.support.service.SupportService;
import com.helpinminutes.api.support.service.SupportService.DeletionRequest;
import com.helpinminutes.api.support.model.SupportTicketCategory;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/support")
public class SupportController {
  private final SupportService support;

  public SupportController(SupportService support) {
    this.support = support;
  }

  @PostMapping("/account-deletion")
  public DeletionRequest requestDeletion(@AuthenticationPrincipal UserPrincipal principal) {
    var ticket = support.createTicket(principal.userId(), principal.role(), new CreateTicketRequest(
        SupportTicketCategory.ACCOUNT_DELETION, "Account deletion", "I request deletion of my account and associated data.", null));
    return new DeletionRequest(ticket.id(), ticket.createdAt());
  }

  @GetMapping("/account-deletion")
  public ResponseEntity<DeletionRequest> deletionRequest(@AuthenticationPrincipal UserPrincipal principal) {
    return ResponseEntity.of(support.deletionRequest(principal.userId()));
  }

  @PostMapping("/tickets")
  public TicketDetailResponse create(
      @AuthenticationPrincipal UserPrincipal principal,
      @Valid @RequestBody CreateTicketRequest req) {
    return support.createTicket(principal.userId(), principal.role(), req);
  }

  @GetMapping("/tickets")
  public List<TicketResponse> myTickets(@AuthenticationPrincipal UserPrincipal principal) {
    return support.listMyTickets(principal.userId());
  }

  @GetMapping("/tickets/{ticketId}")
  public TicketDetailResponse myTicket(
      @AuthenticationPrincipal UserPrincipal principal,
      @PathVariable UUID ticketId) {
    return support.getMyTicket(principal.userId(), ticketId);
  }

  @PostMapping("/tickets/{ticketId}/messages")
  public TicketMessageResponse addMessage(
      @AuthenticationPrincipal UserPrincipal principal,
      @PathVariable UUID ticketId,
      @Valid @RequestBody AddMessageRequest req) {
    return support.addMyMessage(principal.userId(), ticketId, req);
  }

  @PostMapping("/tickets/{ticketId}/handoff")
  public TicketDetailResponse handoff(
      @AuthenticationPrincipal UserPrincipal principal,
      @PathVariable UUID ticketId,
      @RequestBody(required = false) SupportHandoffRequest req) {
    return support.handoffToAdmin(principal.userId(), ticketId, req);
  }
}
