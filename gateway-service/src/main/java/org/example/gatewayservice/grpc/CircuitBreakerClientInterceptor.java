package org.example.gatewayservice.grpc;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.grpc.*;
import io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener;

import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;

/**
 * Stops calling a service that keeps failing, so requests fail at once instead of each waiting for its deadline, and
 * the service gets room to recover.
 *
 * <p>Only signs of an unhealthy service count as failures. Refusals such as {@code NOT_FOUND} or
 * {@code RESOURCE_EXHAUSTED} are normal answers and count as successes: otherwise one client sending bad requests
 * could cut off everyone else.
 */
public class CircuitBreakerClientInterceptor implements ClientInterceptor {

    private static final Set<Status.Code> FAILURES = EnumSet.of(
            Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED, Status.Code.INTERNAL, Status.Code.UNKNOWN);

    private final CircuitBreaker breaker;
    private final Duration openDuration;

    public CircuitBreakerClientInterceptor(CircuitBreaker breaker, Duration openDuration) {
        this.breaker = breaker;
        this.openDuration = openDuration;
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method,
                                                               CallOptions callOptions, Channel channel) {
        return new ClientInterceptors.CheckedForwardingClientCall<>(channel.newCall(method, callOptions)) {

            // Permission is taken here and not in interceptCall, because only a started call is sure to end in
            // onClose. A permission that is never given back could keep a half-open breaker half-open forever.
            @Override
            protected void checkedStart(Listener<RespT> listener, Metadata headers) {
                if (!breaker.tryAcquirePermission()) {
                    throw Status.UNAVAILABLE
                            .withCause(new CircuitOpenException(breaker.getName(), openDuration))
                            .asRuntimeException();
                }

                long startedAt = breaker.getCurrentTimestamp();
                try {
                    delegate().start(new SimpleForwardingClientCallListener<>(listener) {
                        @Override
                        public void onClose(Status status, Metadata trailers) {
                            record(status, startedAt);
                            super.onClose(status, trailers);
                        }
                    }, headers);
                } catch (RuntimeException e) {
                    breaker.releasePermission();
                    throw e;
                }
            }
        };
    }

    private void record(Status status, long startedAt) {
        long duration = breaker.getCurrentTimestamp() - startedAt;

        if (status.getCode() == Status.Code.CANCELLED) {
            breaker.releasePermission(); // abandoned by the caller, which says nothing about the service
        } else if (FAILURES.contains(status.getCode())) {
            breaker.onError(duration, breaker.getTimestampUnit(), status.asRuntimeException());
        } else {
            breaker.onSuccess(duration, breaker.getTimestampUnit());
        }
    }
}
