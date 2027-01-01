package org.example.paymentservice.repository;

import org.example.paymentservice.model.PaymentSignature;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PaymentSignatureRepository extends JpaRepository<PaymentSignature, UUID> {

    Optional<PaymentSignature> findByPaymentId(UUID paymentId);
}
