package org.example.paymentservice.core.config;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Subscribes to Redis in the background and keeps trying until it works. Payments don't need Redis: without it, a
 * caller who waits for a result just gets it at the end of the wait.
 *
 * <p>Only the first subscription is made here. The container restores one that breaks later by itself.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RedisSubscriptionStarter {

    private final RedisMessageListenerContainer container;

    @Value("${app.redis.subscribe-retry-interval:5s}")
    private Duration retryInterval;

    private volatile Thread starter;

    @EventListener(ApplicationReadyEvent.class)
    public void subscribe() {
        starter = Thread.ofVirtual().name("redis-subscription-starter").start(this::subscribeUntilItWorks);
    }

    @PreDestroy
    void stop() {
        if (starter != null) {
            starter.interrupt();
        }
    }

    private void subscribeUntilItWorks() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                container.start();
                return;
            } catch (RuntimeException e) {
                log.warn("Could not subscribe to Redis, trying again in {}: {}", retryInterval, e.getMessage());
                // A failed start leaves the container marked as running, and start() would then do nothing
                container.stop();
            }

            try {
                Thread.sleep(retryInterval);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
