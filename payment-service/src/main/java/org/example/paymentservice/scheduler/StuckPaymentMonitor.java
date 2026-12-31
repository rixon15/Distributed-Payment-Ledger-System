package org.example.paymentservice.scheduler;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.service.recovery.RecoveryProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tells someone about payments that don't finish, long before recovery gives up. Includes AUTHORIZED ones, whose
 * ledger answer got lost: recovery can't help those, so nothing else would ever notice them.
 */
@Slf4j
@Component
public class StuckPaymentMonitor {

    private final PaymentRepository paymentRepository;
    private final RecoveryProperties properties;
    private final AtomicLong stuck;
    private final AtomicLong inReview;

    public StuckPaymentMonitor(PaymentRepository paymentRepository, RecoveryProperties properties,
                               MeterRegistry meterRegistry) {
        this.paymentRepository = paymentRepository;
        this.properties = properties;
        this.stuck = meterRegistry.gauge("payments.stuck", new AtomicLong());
        this.inReview = meterRegistry.gauge("payments.in_review", new AtomicLong());
    }

    @Scheduled(fixedDelayString = "${app.recovery.monitor-interval}")
    public void check() {
        stuck.set(paymentRepository.countUnfinishedSince(LocalDateTime.now().minus(properties.alertAfter())));
        inReview.set(paymentRepository.countInReview());

        if (stuck.get() > 0) {
            log.error("ALERT: {} payments are unfinished for more than {}", stuck, properties.alertAfter());
        }
        if (inReview.get() > 0) {
            log.warn("{} payments wait for a manual review", inReview);
        }
    }
}
