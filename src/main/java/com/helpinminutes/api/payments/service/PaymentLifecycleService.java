package com.helpinminutes.api.payments.service;

import com.helpinminutes.api.batches.model.BookingBatchEntity;
import com.helpinminutes.api.batches.model.BookingBatchStatus;
import com.helpinminutes.api.batches.model.BatchPaymentMode;
import com.helpinminutes.api.batches.repo.BookingBatchRepository;
import com.helpinminutes.api.errors.ConflictException;
import com.helpinminutes.api.notifications.service.NotificationQueueService;
import com.helpinminutes.api.mediator.repo.MediatorJobWorkerRepository;
import com.helpinminutes.api.notifications.service.PushNotificationService;
import com.helpinminutes.api.payments.gateway.RazorpayGateway;
import com.helpinminutes.api.payments.model.PaymentCollectionMode;
import com.helpinminutes.api.payments.model.PaymentEntity;
import com.helpinminutes.api.payments.model.PaymentFulfillmentStatus;
import com.helpinminutes.api.payments.model.PaymentStatus;
import com.helpinminutes.api.payments.repo.PaymentRepository;
import com.helpinminutes.api.realtime.RealtimePublisher;
import com.helpinminutes.api.tasks.model.TaskEntity;
import com.helpinminutes.api.tasks.model.TaskStatus;
import com.helpinminutes.api.tasks.repo.TaskRepository;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class PaymentLifecycleService {
  private static final Logger log = LoggerFactory.getLogger(PaymentLifecycleService.class);
  private static final int MAX_REFUND_ATTEMPTS = 10;

  private final PaymentRepository payments;
  private final TaskRepository tasks;
  private final BookingBatchRepository batches;
  private final MediatorJobWorkerRepository workers;
  private final NotificationQueueService notificationQueue;
  private final RealtimePublisher realtime;
  private final PushNotificationService pushNotifications;
  private final RazorpayGateway razorpay;
  private final TransactionTemplate transactions;
  private final Executor realtimeDispatchExecutor;
  private final org.springframework.context.ApplicationEventPublisher eventPublisher;
  private final com.helpinminutes.api.moderation.service.AiTaskModerationService aiTaskModeration;
  private final com.helpinminutes.api.batches.service.BookingBatchService bookingBatchService;
  private final com.helpinminutes.api.common.SchedulerLock schedulerLock;

  @Value("${PAYMENT_PENDING_EXPIRY_MINUTES:30}")
  private long paymentPendingExpiryMinutes = 30;

  public PaymentLifecycleService(
      com.helpinminutes.api.common.SchedulerLock schedulerLock,
      PaymentRepository payments,
      TaskRepository tasks,
      BookingBatchRepository batches,
      MediatorJobWorkerRepository workers,
      NotificationQueueService notificationQueue,
      RealtimePublisher realtime,
      PushNotificationService pushNotifications,
      RazorpayGateway razorpay,
      PlatformTransactionManager transactionManager,
      @Qualifier("realtimeDispatchExecutor") Executor realtimeDispatchExecutor,
      org.springframework.context.ApplicationEventPublisher eventPublisher,
      com.helpinminutes.api.moderation.service.AiTaskModerationService aiTaskModeration,
      @org.springframework.context.annotation.Lazy com.helpinminutes.api.batches.service.BookingBatchService bookingBatchService) {
    this.payments = payments;
    this.tasks = tasks;
    this.batches = batches;
    this.workers = workers;
    this.notificationQueue = notificationQueue;
    this.realtime = realtime;
    this.pushNotifications = pushNotifications;
    this.razorpay = razorpay;
    this.transactions = new TransactionTemplate(transactionManager);
    this.realtimeDispatchExecutor = realtimeDispatchExecutor;
    this.eventPublisher = eventPublisher;
    this.aiTaskModeration = aiTaskModeration;
    this.bookingBatchService = bookingBatchService;
    this.schedulerLock = schedulerLock;
  }

  @Transactional
  public void activateCapturedPayment(PaymentEntity payment) {
    if (payment == null || payment.getStatus() != PaymentStatus.CAPTURED) return;
    if (payment.getTaskId() != null) {
      TaskEntity task = tasks.findById(payment.getTaskId()).orElse(null);
      if (task != null && task.getStatus() == TaskStatus.CANCELLED) {
        queueRefund(payment, payment.getAmountPaise());
        return;
      }
      activateTask(payment.getTaskId());
    }
    if (payment.getBatchId() != null) {
      BookingBatchEntity batch = batches.findById(payment.getBatchId()).orElse(null);
      if (batch != null && batch.getStatus() == BookingBatchStatus.CANCELLED) {
        queueRefund(payment, payment.getAmountPaise());
        return;
      }
      activateBatch(payment.getBatchId());
    }
  }

  @org.springframework.beans.factory.annotation.Autowired
  private LedgerService ledger;

  private void activateTask(UUID taskId) {
    TaskEntity task = tasks.findByIdForUpdate(taskId).orElse(null);
    if (task != null && task.getStatus() == TaskStatus.COMPLETED
        && task.getPaymentCollectionMode() == PaymentCollectionMode.PAY_AFTER_SERVICE) {
      if (ledger != null) ledger.recordVerifiedPostpaidPayment(task);
      return;
    }
    if (task == null || task.getStatus() != TaskStatus.PAYMENT_PENDING) return;
    
    // Run AI safety check synchronously!
    TaskStatus finalStatus = aiTaskModeration.moderateTaskSynchronously(task);

    if (finalStatus == TaskStatus.SEARCHING) {
      notificationQueue.enqueueMatchingDispatch(task);
    }
    publishTaskActivated(task);
  }

  private void runAfterCommit(Runnable action) {
    Runnable submit = () -> realtimeDispatchExecutor.execute(action);
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          submit.run();
        }
      });
    } else {
      submit.run();
    }
  }

  private void activateBatch(UUID batchId) {
    bookingBatchService.activateCapturedBatch(batchId);
  }

  @Transactional
  public void bindHelper(UUID taskId, UUID helperId) {
    payments.findTopByTaskIdAndStatusInOrderByCreatedAtDesc(
        taskId, java.util.List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED))
        .ifPresent(payment -> {
          payment.setHelperId(helperId);
          payments.save(payment);
        });
  }

  @Transactional
  public void bindMediator(UUID batchId, UUID mediatorId) {
    payments.findTopByBatchIdAndStatusInOrderByCreatedAtDesc(
        batchId, java.util.List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED))
        .ifPresent(payment -> {
          payment.setMediatorId(mediatorId);
          payments.save(payment);
        });
  }

  @Transactional
  public void releaseTaskEarning(TaskEntity task) {
    if (task == null || task.getPaymentCollectionMode() != PaymentCollectionMode.ONLINE_PREPAID) return;
    // Mediator-managed crew is settled from the consolidated batch payment.
    if (workers.findByTaskId(task.getId()).isPresent()) return;
    PaymentEntity payment = payments.findTopByTaskIdAndStatusInOrderByCreatedAtDesc(
            task.getId(), java.util.List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED))
        .orElseThrow(() -> new ConflictException("Prepaid funds could not be verified"));
    payment.setHelperId(task.getAssignedHelperId());
    payment.setFulfillmentStatus(PaymentFulfillmentStatus.EARNED);
    if (payment.getEarningReleasedAt() == null) payment.setEarningReleasedAt(Instant.now());
    payments.save(payment);
  }

  @Transactional
  public void releaseBatchEarnings(BookingBatchEntity batch) {
    if (batch == null || batch.getPaymentCollectionMode() != PaymentCollectionMode.ONLINE_PREPAID) return;
    PaymentEntity payment = payments.findTopByBatchIdAndStatusInOrderByCreatedAtDesc(
            batch.getId(), java.util.List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED))
        .orElseThrow(() -> new ConflictException("Prepaid crew funds could not be verified"));
    payment.setMediatorId(batch.getPaymentMode() == BatchPaymentMode.CONSOLIDATED_MEDIATOR
        ? batch.getMediatorId()
        : null);
    long earnedPaise = workers.findByBatchId(batch.getId()).stream()
        .filter(worker -> "EARNED".equals(worker.getPaymentStatus())
            || "VIA_MEDIATOR".equals(worker.getPaymentStatus()))
        .map(worker -> worker.getPaymentAmountPaise() == null ? 0L : worker.getPaymentAmountPaise())
        .reduce(0L, Math::addExact);
    long refundPaise = Math.max(0L, payment.getAmountPaise() - earnedPaise);
    if (refundPaise > 0L) {
      queueRefund(payment, refundPaise);
      return;
    }
    markEarned(payment);
    payments.save(payment);
  }

  @Transactional
  public void requestTaskRefund(TaskEntity task) {
    if (task == null || task.getPaymentCollectionMode() != PaymentCollectionMode.ONLINE_PREPAID) return;
    payments.findTopByTaskIdAndStatusInOrderByCreatedAtDesc(
        task.getId(), java.util.List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED))
        .ifPresent(payment -> queueRefund(payment, payment.getAmountPaise()));
  }

  @Transactional
  public void requestBatchRefund(BookingBatchEntity batch) {
    if (batch == null || batch.getPaymentCollectionMode() != PaymentCollectionMode.ONLINE_PREPAID) return;
    payments.findTopByBatchIdAndStatusInOrderByCreatedAtDesc(
        batch.getId(), java.util.List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED))
        .ifPresent(payment -> queueRefund(payment, payment.getAmountPaise()));
  }

  private void queueRefund(PaymentEntity payment, long amountPaise) {
    if (payment.getFulfillmentStatus() == PaymentFulfillmentStatus.REFUNDED
        || payment.getFulfillmentStatus() == PaymentFulfillmentStatus.EARNED) return;
    long requested = Math.min(payment.getAmountPaise(), Math.max(1L, amountPaise));
    payment.setFulfillmentStatus(PaymentFulfillmentStatus.REFUND_PENDING);
    payment.setRefundRequestedAmountPaise(requested);
    if (payment.getRefundRequestedAt() == null) payment.setRefundRequestedAt(Instant.now());
    payment.setRefundLastError(null);
    payments.save(payment);
  }

  @Scheduled(fixedDelayString = "${PAYMENT_REFUND_RETRY_MS:60000}")
  public void processPendingRefunds() {
    // Guarded: two instances running this concurrently would issue duplicate
    // Razorpay refunds for the same payment.
    schedulerLock.runExclusively("payments.refund-retry", this::processPendingRefundsLocked);
  }

  private void processPendingRefundsLocked() {
    for (PaymentEntity row : payments.findTop50ByFulfillmentStatusAndRefundAttemptsLessThanOrderByUpdatedAtAsc(
        PaymentFulfillmentStatus.REFUND_PENDING, MAX_REFUND_ATTEMPTS)) {
      // Scheduled calls do not pass through this bean's transactional proxy.
      // Give every refund its own transaction so one provider failure cannot block the batch.
      transactions.executeWithoutResult(ignored -> processRefund(row.getId()));
    }
  }

  @Transactional
  public void processRefund(UUID paymentId) {
    PaymentEntity payment = payments.findByIdForUpdate(paymentId).orElse(null);
    if (payment == null || payment.getFulfillmentStatus() != PaymentFulfillmentStatus.REFUND_PENDING) return;
    if (payment.getProviderPaymentId() == null || payment.getProviderPaymentId().isBlank()) {
      payment.setRefundAttempts(payment.getRefundAttempts() + 1);
      payment.setRefundLastError("Captured payment ID is unavailable");
      payments.save(payment);
      return;
    }
    long requested = payment.getRefundRequestedAmountPaise() == null
        ? payment.getAmountPaise()
        : payment.getRefundRequestedAmountPaise();
    long remaining = requested - Math.max(0L, payment.getAmountRefundedPaise());
    if (remaining <= 0) {
      completeRefundReconciliation(payment);
      return;
    }
    try {
      String receipt = "refund_" + payment.getId().toString().replace("-", "").substring(0, 20);
      RazorpayGateway.RefundResult refund = razorpay.refundPayment(payment.getProviderPaymentId(), remaining, receipt);
      payment.setRefundAttempts(payment.getRefundAttempts() + 1);
      payment.setRefundLastError(null);
      payment.setProviderRefundId(refund.id());
      payment.setFulfillmentStatus(PaymentFulfillmentStatus.REFUND_PROCESSING);
      payments.save(payment);
    } catch (Exception e) {
      payment.setRefundAttempts(payment.getRefundAttempts() + 1);
      payment.setRefundLastError(safeError(e.getMessage()));
      payments.save(payment);
      log.warn("Refund request failed for payment {} attempt {}", paymentId, payment.getRefundAttempts());
    }
  }

  public void completeRefundReconciliation(PaymentEntity payment) {
    if (payment.getAmountRefundedPaise() >= payment.getAmountPaise()) {
      payment.setStatus(PaymentStatus.REFUNDED);
      payment.setFulfillmentStatus(PaymentFulfillmentStatus.REFUNDED);
      payment.setRefundedAt(Instant.now());
    } else if (isCompletedTarget(payment)) {
      markEarned(payment);
    } else {
      payment.setFulfillmentStatus(PaymentFulfillmentStatus.HELD);
    }
    payments.save(payment);
  }

  @Scheduled(fixedDelayString = "${PAYMENT_PENDING_CLEANUP_MS:60000}")
  public void expireUnpaidBookings() {
    schedulerLock.runExclusively("payments.expire-unpaid", this::expireUnpaidBookingsLocked);
  }

  /** Transaction is provided by SchedulerLock; see the note there. */
  public void expireUnpaidBookingsLocked() {
    Instant cutoff = Instant.now().minusSeconds(Math.max(10L, paymentPendingExpiryMinutes) * 60L);
    for (TaskEntity task : tasks.findTop100ByStatusAndCreatedAtBefore(TaskStatus.PAYMENT_PENDING, cutoff)) {
      task.setStatus(TaskStatus.CANCELLED);
      task.setCancelReason("Payment was not completed in time");
      task.setCancelledByRole("SYSTEM");
      task.setCancelledAt(Instant.now());
      tasks.save(task);
      publishCancelledTask(task);
    }
    for (BookingBatchEntity batch : batches.findTop100ByStatusAndCreatedAtBefore(
        BookingBatchStatus.PAYMENT_PENDING, cutoff)) {
      batch.setStatus(BookingBatchStatus.CANCELLED);
      batches.save(batch);
    }
  }

  private boolean isCompletedTarget(PaymentEntity payment) {
    if (payment.getTaskId() != null) {
      return tasks.findById(payment.getTaskId())
          .map(task -> task.getStatus() == TaskStatus.COMPLETED).orElse(false);
    }
    if (payment.getBatchId() != null) {
      return batches.findById(payment.getBatchId())
          .map(batch -> batch.getStatus() == BookingBatchStatus.MEDIATOR_COMPLETED).orElse(false);
    }
    return false;
  }

  private static void markEarned(PaymentEntity payment) {
    payment.setFulfillmentStatus(PaymentFulfillmentStatus.EARNED);
    if (payment.getEarningReleasedAt() == null) payment.setEarningReleasedAt(Instant.now());
  }

  private void publishCancelledTask(TaskEntity task) {
    realtime.publish("task_status_changed", Map.of(
          "taskId", task.getId().toString(),
          "buyerId", task.getBuyerId().toString(),
          "status", TaskStatus.CANCELLED.name()));
  }

  private void publishTaskActivated(TaskEntity task) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("taskId", task.getId().toString());
    payload.put("buyerId", task.getBuyerId().toString());
    payload.put("status", task.getStatus().name());
    if (task.getTitle() != null) payload.put("title", task.getTitle());
    if (task.getUrgency() != null) payload.put("urgency", task.getUrgency().name());
    realtime.publish("task_created", payload);
    runAfterCommit(() -> pushNotifications.notifyTaskCreatedMonitor(task));
  }

  private static String safeError(String message) {
    String value = message == null ? "Refund provider unavailable" : message.replaceAll("[\\r\\n]", " ").trim();
    return value.length() <= 500 ? value : value.substring(0, 500);
  }
}
