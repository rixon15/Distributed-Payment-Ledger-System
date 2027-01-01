package org.example.paymentservice.service.implementation;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.paymentservice.core.exception.ApprovalRequiredException;
import org.example.paymentservice.core.exception.IdempotencyKeyReusedException;
import org.example.paymentservice.core.exception.InvalidPaymentException;
import org.example.paymentservice.core.exception.PaymentNotFoundException;
import org.example.paymentservice.core.exception.VelocityLimitExceededException;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.*;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.repository.PaymentSignatureRepository;
import org.example.paymentservice.signature.SignatureVerifier;
import org.example.paymentservice.signature.SignedRequest;
import org.example.paymentservice.service.PaymentService;
import org.example.paymentservice.service.RequestFingerprint;
import org.example.paymentservice.service.approval.ApprovalPolicy;
import org.example.paymentservice.service.strategy.PaymentStrategy;
import org.example.paymentservice.service.velocity.VelocityLimiter;
import org.example.paymentservice.simulator.riskengine.dto.RiskRequest;
import org.example.paymentservice.simulator.riskengine.dto.RiskResponse;
import org.example.paymentservice.simulator.riskengine.dto.RiskStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Main payment orchestration service.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>validate idempotency and persist initial payment record,</li>
 *   <li>execute risk check,</li>
 *   <li>dispatch to type-specific strategy,</li>
 *   <li>handle recovery of stuck pending payments.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentServiceImp implements PaymentService {

    private final PaymentRepository paymentRepository;
    private final PaymentSignatureRepository signatureRepository;
    private final List<PaymentStrategy> strategyList;
    private final RestClient restClient;
    private final TransactionTemplate tx;
    private final VelocityLimiter velocityLimiter;
    private final ApprovalPolicy approvalPolicy;
    private final MeterRegistry meterRegistry;

    private final Map<PaymentType, PaymentStrategy> strategyMap = new EnumMap<>(PaymentType.class);

    @Value("${app.risk-engine.url}")
    private String riskEngineUrl;

    /**
     * Builds enum-dispatch strategy map at startup.
     */
    @PostConstruct
    public void initStrategies() {
        log.info("Initializing Payment Strategies...");

        for (PaymentType type : PaymentType.values()) {
            strategyList.stream()
                    .filter(strategy -> strategy.supports(type))
                    .findFirst()
                    .ifPresentOrElse(
                            strategy -> strategyMap.put(type, strategy),
                            () -> log.warn("No strategy found for PaymentType: {}", type)
                    );
        }

        log.info("Strategy Map built with {} entries", strategyMap.size());
    }

    /**
     * Validates and orchestrates a new payment request end-to-end.
     *
     * <p>Creates a pending payment row first, then performs risk screening and strategy execution. The row's unique
     * key on user and idempotency key is what makes sure only one of several identical requests gets that far.
     */
    @Override
    public Payment processPayment(UUID senderId, PaymentRequest request, SignedRequest signedRequest,
                                  boolean approved) {

        PaymentStrategy strategy = strategyMap.get(request.type());

        if (strategy == null) {
            throw new UnsupportedOperationException("No strategy found for type: " + request.type());
        }

        if (request.type() == PaymentType.TRANSFER && senderId.equals(request.receiverId())) {
            log.warn("Blocked self-transfer attempt for user: {}", senderId);
            throw new InvalidPaymentException("You cannot transfer money to your own account.");
        }

        String fingerprint = RequestFingerprint.of(request);

        Optional<Payment> existing =
                paymentRepository.findByUserIdAndIdempotencyKey(senderId, request.idempotencyKey());

        if (existing.isPresent()) {
            return repeated(existing.get(), fingerprint);
        }

        Payment payment;

        try {
            Creation creation = tx.execute(_ -> create(senderId, request, fingerprint, signedRequest, approved));

            if (!creation.isNew()) {
                return repeated(creation.payment(), fingerprint);
            }
            payment = creation.payment();
        } catch (VelocityLimitExceededException e) {
            log.warn("SECURITY: refused {} of {} {} by user {}, limit {} reached", request.type(), request.amount(),
                    request.currency(), senderId, e.getLimit());
            meterRegistry.counter("payments.velocity.refused", "limit", e.getLimit().name()).increment();
            throw e;
        } catch (ApprovalRequiredException e) {
            log.info("{} of user {} needs an approval: {}", request.type(), senderId, e.getReason());
            meterRegistry.counter("payments.approval.required", "reason", e.getReason().name()).increment();
            throw e;
        } catch (DataIntegrityViolationException e) {
            if (!isIdempotencyConstraintViolation(e)) {
                throw e;
            }

            // An identical request was faster. Postgres made us wait for its commit, so its row is visible now.
            return repeated(
                    paymentRepository.findByUserIdAndIdempotencyKey(senderId, request.idempotencyKey()).orElseThrow(() -> e),
                    fingerprint);
        }

        log.info("Processing {} {} of user {}", request.type(), payment.getId(), senderId);

        RiskResponse riskResult = checkRisk(senderId, request);

        switch (riskResult.status()) {
            case REJECTED -> handleRiskFailure(payment, riskResult.reason());
            case MANUAL_REVIEW -> handleManualReview(payment, riskResult.reason());
            case APPROVED -> strategy.execute(payment, request);
        }

        // Read again: a strategy may have saved the payment in several steps, or the ledger may have answered already
        return paymentRepository.findById(payment.getId())
                .orElseThrow(() -> new PaymentNotFoundException(payment.getId()));
    }

    @Override
    public Payment getPayment(UUID callerId, UUID paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));

        if (!payment.getUserId().equals(callerId)) {
            // Ids are random, so nobody gets here by a typo. The caller must not learn that the payment exists.
            log.warn("SECURITY: user {} asked for payment {} of another user", callerId, paymentId);
            throw new PaymentNotFoundException(paymentId);
        }

        return payment;
    }

    private record Creation(Payment payment, boolean isNew) {
    }

    private Creation create(UUID senderId, PaymentRequest request, String fingerprint, SignedRequest signedRequest,
                            boolean approved) {
        if (velocityLimiter.appliesTo(request.type())) {
            velocityLimiter.lock(senderId);

            // While we waited for the lock, an identical request may have been saved. That one must be returned, and
            // not be counted against this one.
            Optional<Payment> existing =
                    paymentRepository.findByUserIdAndIdempotencyKey(senderId, request.idempotencyKey());
            if (existing.isPresent()) {
                return new Creation(existing.get(), false);
            }

            // First, so that nobody is asked to approve a payment that would be refused anyway
            velocityLimiter.check(senderId, request);
            if (!approved) {
                approvalPolicy.check(senderId, request);
            }
        }

        Payment payment = paymentRepository.saveAndFlush(newPayment(senderId, request, fingerprint, approved));
        signatureRepository.save(evidence(payment, signedRequest));

        return new Creation(payment, true);
    }

    private static PaymentSignature evidence(Payment payment, SignedRequest request) {
        return PaymentSignature.builder()
                .paymentId(payment.getId())
                .targetUri(request.targetUri())
                .body(request.body())
                .signatureInput(request.signatureInput())
                .signature(request.signature())
                .publicKey(SignatureVerifier.essentialKey(request.publicKey()))
                .createdAt(Instant.now())
                .build();
    }

    private static Payment newPayment(UUID senderId, PaymentRequest request, String fingerprint, boolean approved) {
        boolean external = request.type() == PaymentType.DEPOSIT || request.type() == PaymentType.WITHDRAWAL;

        return Payment.builder()
                .userId(senderId)
                .receiverId(external ? senderId : request.receiverId())
                .type(request.type())
                .idempotencyKey(request.idempotencyKey())
                .requestFingerprint(fingerprint)
                .amount(request.amount())
                .currency(CurrencyType.valueOf(request.currency()))
                .approved(approved)
                .status(PaymentStatus.PENDING)
                .createdAt(LocalDateTime.now())
                .build();
    }

    private static Payment repeated(Payment existing, String fingerprint) {
        if (!existing.getRequestFingerprint().equals(fingerprint)) {
            log.warn("User {} reused the idempotency key of payment {} for a different request",
                    existing.getUserId(), existing.getId());
            throw new IdempotencyKeyReusedException();
        }

        return existing;
    }

    /**
     * Retries processing for payments marked as recoverable. Deliberately not transactional: what is saved before a
     * bank call must be committed before it, and no connection should be held while waiting for the bank.
     */
    @Override
    public void resumeProcessing(UUID paymentId) {

        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));

        log.info("Resuming processing for payment {}", payment.getId());

        if (payment.getStatus() != PaymentStatus.RECOVERING && payment.getStatus() != PaymentStatus.PENDING) {
            log.warn("Payment {} is not in a resumable state (Status: {}). Skipping.", paymentId, payment.getStatus());
            return;
        }
        PaymentRequest request = payment.mapToRequest();

        PaymentStrategy strategy = strategyList.stream()
                .filter(s -> s.supports(payment.getType()))
                .findFirst()
                .orElseThrow(() -> new UnsupportedOperationException("Strategy not supported"));

        // The bank may have paid already, so it is too late for a risk decision. Or an operator has made it.
        if (payment.isBankStepStarted() || payment.isRiskCleared()) {
            strategy.execute(payment, request);
            return;
        }

        RiskResponse riskResult = checkRisk(payment.getUserId(), request);
        log.info("Rechecked risk result for payment {}: {}", payment.getId(), riskResult.status());

        // The ledger may be reserving a stuck withdrawal right now, so it can't simply be failed
        if (riskResult.status() == RiskStatus.MANUAL_REVIEW ||
                (riskResult.status() == RiskStatus.REJECTED && payment.getType() == PaymentType.WITHDRAWAL)) {
            handleManualReview(payment, riskResult.reason());
            return;
        }

        if (riskResult.status() == RiskStatus.REJECTED) {
            handleRiskFailure(payment, riskResult.reason());
            return;
        }

        strategy.execute(payment, request);
    }

    private boolean isIdempotencyConstraintViolation(DataIntegrityViolationException e) {
        String rootMessage = e.getMostSpecificCause().getMessage();
        return rootMessage != null && rootMessage.contains("uc_payments_user_id_idempotency_key");
    }

    /**
     * Calls risk engine and normalizes failure into rejected risk response.
     */
    private RiskResponse checkRisk(UUID senderId, PaymentRequest request) {
        try {
            RiskResponse response = restClient.post()
                    .uri(riskEngineUrl + "/evaluate")
                    .body(new RiskRequest(senderId, request.amount(), "user-ip"))
                    .retrieve()
                    .body(RiskResponse.class);

            return response != null ? response : new RiskResponse(RiskStatus.REJECTED, "Empty Response");
        } catch (Exception e) {
            log.error("Risk Engine unreachable", e);
            return new RiskResponse(RiskStatus.REJECTED, "Risk Service Unavailable");
        }
    }

    /**
     * Marks payment as failed due to risk rejection. The ledger is not told: it has
     * not heard of the payment yet.
     */
    private void handleRiskFailure(Payment payment, String reason) {
        tx.executeWithoutResult(_ -> {
            payment.setStatus(PaymentStatus.FAILED);
            payment.setFailureReason(FailureReason.REFUSED);
            payment.setErrorMessage("Risk rejected: " + reason);
            paymentRepository.save(payment);
        });
    }

    /** The ledger is not told: it has either not heard of the payment, or only holds the funds. */
    private void handleManualReview(Payment payment, String reason) {
        log.warn("Payment {} flagged for MANUAL REVIEW: {}", payment.getId(), reason);

        tx.executeWithoutResult(_ -> {
            payment.sendToReview(ReviewReason.RISK, reason);
            paymentRepository.save(payment);
        });
    }

}
