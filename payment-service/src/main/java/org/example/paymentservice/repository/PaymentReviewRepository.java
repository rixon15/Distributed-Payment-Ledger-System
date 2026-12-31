package org.example.paymentservice.repository;

import org.example.paymentservice.model.PaymentReview;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface PaymentReviewRepository extends JpaRepository<PaymentReview, UUID> {

    List<PaymentReview> findByPaymentIdOrderByCreatedAt(UUID paymentId);
}
