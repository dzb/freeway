package com.jujin.freeway.cloud.rpc;

import com.jujin.freeway.cloud.resilience.CircuitBreaker;
import com.jujin.freeway.cloud.resilience.RateLimiter;
import com.jujin.freeway.cloud.resilience.RetryBudget;
import com.jujin.freeway.cloud.resilience.RetryBudgetDefault;
import com.jujin.freeway.cloud.resilience.Retryer;
import com.jujin.freeway.cloud.rpc.internal.ResiliencePolicy;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the resilience state machine in {@link ResiliencePolicy}:
 * the loop semantics are pinned with fakes for breaker/limiter/retryer and a
 * synthetic transport — no HTTP, no discovery, no real backoff sleeps.
 */
class ResiliencePolicyTest {

    private static ResiliencePolicy policy(Retryer retryer) {
        return new ResiliencePolicy(retryer, null, null);
    }

    private static RpcResponse ok() {
        return new RpcResponse(200, Map.of(), new byte[0]);
    }

    private static RpcException connectFailure() {
        return RpcException.connect("svc", new IOException("down"));
    }

    @Test
    void successReturnsResponseAndCountsBreakerSuccess() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(Retryer.NO_RETRY);
        AtomicInteger attempts = new AtomicInteger();

        RpcResponse response = policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true,
            () -> {
                attempts.incrementAndGet();
                return ok();
            });

        assertEquals(200, response.status());
        assertEquals(1, attempts.get());
        assertEquals(1, breaker.successes);
        assertEquals(0, breaker.failures);
    }

    @Test
    void rateLimitRejectionFailsFastBeforeBreakerOrAttempt() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(Retryer.NO_RETRY);
        AtomicInteger attempts = new AtomicInteger();

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.withPermits(0), true, () -> {
                attempts.incrementAndGet();
                return ok();
            }));

        assertFalse(ex.retryable(), "a local rate-limit rejection is not retryable");
        assertEquals(0, attempts.get(), "the transport must never be reached");
        assertEquals(0, breaker.allowCalls,
            "a local rejection must not consume a half-open probe — rate limit runs first");
    }

    @Test
    void openCircuitFailsFastAfterRateLimitWithoutAttempt() {
        FakeBreaker breaker = FakeBreaker.open();
        FakeLimiter limiter = FakeLimiter.withPermits(1);
        ResiliencePolicy policy = policy(Retryer.NO_RETRY);
        AtomicInteger attempts = new AtomicInteger();

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, limiter, true, () -> {
                attempts.incrementAndGet();
                return ok();
            }));

        assertFalse(ex.retryable(), "an open circuit is a local rejection");
        assertEquals(0, attempts.get());
        assertEquals(0, limiter.permits(), "the rate limiter ran before the breaker check");
    }

    @Test
    void callerBoundedTimeoutDoesNotCountAgainstTheBreaker() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(Retryer.NO_RETRY);
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();

        assertThrows(RpcException.class,
            () -> policy.run("svc", deadline, breaker, FakeLimiter.unlimited(), true, () -> {
                throw RpcException.timeout("svc");
            }));
        assertEquals(0, breaker.failures,
            "the caller's deadline ending an attempt is not a service failure");

        assertThrows(RpcException.class,
            () -> policy.run("svc", deadline, breaker, FakeLimiter.unlimited(), true, () -> {
                throw RpcException.timeout("svc", new IOException("read timed out"));
            }));
        assertEquals(1, breaker.failures,
            "a transport timeout with a cause still counts against the service");
    }

    @Test
    void retryableFailuresRetryWithBackoffThenSucceed() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(5, 0));
        AtomicInteger attempts = new AtomicInteger();

        RpcResponse response = policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true,
            () -> {
                if (attempts.incrementAndGet() < 3) {
                    throw connectFailure();
                }
                return ok();
            });

        assertEquals(200, response.status());
        assertEquals(3, attempts.get(), "two retryable failures, then success");
        assertEquals(2, breaker.failures, "each retryable failure counts against the window");
        assertEquals(1, breaker.successes);
    }

    @Test
    void retryerExhaustionPropagatesTheLastFailure() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(1, 0));
        AtomicInteger attempts = new AtomicInteger();

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true, () -> {
                attempts.incrementAndGet();
                throw connectFailure();
            }));

        assertTrue(ex.retryable());
        assertEquals(2, attempts.get(), "initial attempt + one retry");
        assertEquals(2, breaker.failures);
    }

    @Test
    void retryBudgetStopsFurtherRetriesAcrossCalls() {
        FakeBreaker breaker = FakeBreaker.closed();
        RetryBudget budget = new RetryBudgetDefault(1);
        ResiliencePolicy policy = new ResiliencePolicy(
            new FakeRetryer(10, 0), null, null, serviceId -> budget);
        AtomicInteger attempts = new AtomicInteger();

        RpcException first = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true, () -> {
                attempts.incrementAndGet();
                throw connectFailure();
            }));
        assertTrue(first.retryable());
        assertEquals(2, attempts.get(), "initial attempt + the one token-backed retry");

        RpcException second = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true, () -> {
                attempts.incrementAndGet();
                throw connectFailure();
            }));
        assertTrue(second.retryable(), "the original failure is propagated when the budget is empty");
        assertEquals(3, attempts.get(),
            "the drained budget fails fast instead of starting another retry loop");
    }

    @Test
    void budgetDenialIsCountedAgainstTheService() {
        FakeBreaker breaker = FakeBreaker.closed();
        RetryBudget budget = new RetryBudgetDefault(1);
        var metrics = new com.jujin.freeway.http.metrics.MetricsDefault();
        ResiliencePolicy policy = new ResiliencePolicy(
            new FakeRetryer(10, 0), null, metrics, serviceId -> budget);

        for (int i = 0; i < 2; i++) {
            assertThrows(RpcException.class,
                () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true, () -> {
                    throw connectFailure();
                }));
        }

        assertEquals(2, metrics.counterValue("cloud.rpc.retry.budget.denied",
            Map.of("service", "svc")),
            "the first call drains the bucket and is denied once; the next call is denied immediately");
    }

    @Test
    void perCallAttemptCapCapsTheRetryer() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(10, 0));
        AtomicInteger attempts = new AtomicInteger();

        RpcException failure = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true, 2, () -> {
                attempts.incrementAndGet();
                throw connectFailure();
            }));

        assertTrue(failure.retryable());
        assertEquals(2, attempts.get(),
            "maxAttempts=2 means the initial attempt plus one retry, even if the Retryer allows more");
    }

    // ==================== idempotency gate ====================

    @Test
    void ambiguousOutcomeRetriesForIdempotentOperations() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(5, 0));
        AtomicInteger attempts = new AtomicInteger();

        RpcResponse response = policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true,
            () -> {
                attempts.incrementAndGet();
                if (attempts.get() < 3) {
                    throw RpcException.timeout("svc");
                }
                return ok();
            });

        assertEquals(200, response.status());
        assertEquals(3, attempts.get(), "a timeout may be replayed for an idempotent operation");
        assertEquals(2, breaker.failures);
    }

    @Test
    void ambiguousOutcomeFailsFastForNonIdempotentOperations() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(5, 0));
        AtomicInteger attempts = new AtomicInteger();

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), false, () -> {
                attempts.incrementAndGet();
                throw RpcException.timeout("svc");
            }));

        assertTrue(ex.retryable(), "timeout is still a retryable class of failure");
        assertTrue(ex.outcomeUnknown(), "a timeout leaves the peer's outcome unknown");
        assertEquals(1, attempts.get(),
            "an ambiguous outcome must NOT be replayed for a non-idempotent operation");
        assertEquals(1, breaker.failures,
            "the failure still counts against the circuit — it is a real service failure");
    }

    @Test
    void serverErrorIsAnAmbiguousOutcome() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(5, 0));
        AtomicInteger attempts = new AtomicInteger();

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), false, () -> {
                attempts.incrementAndGet();
                throw RpcException.http("svc", 503);
            }));

        assertTrue(ex.retryable());
        assertTrue(ex.outcomeUnknown(), "the peer may have applied the request before answering 5xx");
        assertEquals(1, attempts.get(), "5xx must not be replayed for a non-idempotent operation");

        // The same failure retries once the operation is marked idempotent.
        RpcResponse response = policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true,
            () -> {
                if (attempts.incrementAndGet() < 3) {
                    throw RpcException.http("svc", 503);
                }
                return ok();
            });
        assertEquals(200, response.status());
        assertEquals(3, attempts.get());
    }

    @Test
    void midFlightTransportFailureIsAnAmbiguousOutcome() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(5, 0));
        AtomicInteger attempts = new AtomicInteger();

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), false, () -> {
                attempts.incrementAndGet();
                throw RpcException.transport("svc", new IOException("connection reset"));
            }));

        assertTrue(ex.retryable());
        assertTrue(ex.outcomeUnknown(), "a reset after send may have delivered the request");
        assertEquals(1, attempts.get(),
            "mid-flight I/O failures must not be replayed for a non-idempotent operation");
    }

    @Test
    void connectFailureRetriesEvenForNonIdempotentOperations() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(5, 0));
        AtomicInteger attempts = new AtomicInteger();

        RpcResponse response = policy.run("svc", 0, breaker, FakeLimiter.unlimited(), false,
            () -> {
                attempts.incrementAndGet();
                if (attempts.get() < 2) {
                    throw connectFailure();
                }
                return ok();
            });

        assertEquals(200, response.status());
        assertEquals(2, attempts.get(),
            "a connect failure never reached the peer — safe to replay any operation");
    }

    @Test
    void nonRetryableLocalRejectionFailsImmediatelyWithoutBreakerAccounting() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(5, 0));
        AtomicInteger attempts = new AtomicInteger();

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true, () -> {
                attempts.incrementAndGet();
                throw RpcException.noInstance("svc");
            }));

        assertFalse(ex.retryable(), "no instance is a configuration error, not retryable");
        assertEquals(1, attempts.get(), "never retried");
        assertEquals(0, breaker.failures,
            "a local rejection outside a probe is not a service failure");
    }

    @Test
    void halfOpenProbeCountsEvenNonRetryableLocalRejections() {
        // While probing, ANY failure is the probe outcome — otherwise a
        // half-open circuit wedges forever on local rejections.
        FakeBreaker breaker = FakeBreaker.halfOpen();
        ResiliencePolicy policy = policy(Retryer.NO_RETRY);

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true,
                () -> {
                    throw RpcException.noInstance("svc");
                }));

        assertFalse(ex.retryable());
        assertEquals(1, breaker.failures,
            "the probe outcome must settle the breaker even though the rejection is local");
    }

    @Test
    void halfOpenProbeSuccessClosesTheCircuit() {
        FakeBreaker breaker = FakeBreaker.halfOpen();
        ResiliencePolicy policy = policy(Retryer.NO_RETRY);

        RpcResponse response = policy.run("svc", 0, breaker, FakeLimiter.unlimited(), true,
            () -> ok());

        assertEquals(200, response.status());
        assertEquals(1, breaker.successes, "a successful probe closes the circuit");
        assertEquals(0, breaker.failures);
    }

    @Test
    void halfOpenProbeSettlesEvenWhenTheCallerDeadlineEndedTheAttempt() {
        // A caller-bounded timeout normally says nothing about the service,
        // but an admitted HALF_OPEN probe still owns the outcome. Leaving it
        // unsettled wedges the circuit until the breaker's re-arm window.
        FakeBreaker breaker = FakeBreaker.halfOpen();
        ResiliencePolicy policy = policy(Retryer.NO_RETRY);
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();

        assertThrows(RpcException.class,
            () -> policy.run("svc", deadline, breaker, FakeLimiter.unlimited(), true, () -> {
                throw RpcException.timeout("svc");
            }));
        assertEquals(1, breaker.failures,
            "the admitted probe must be settled even by a caller-bounded timeout");
    }

    @Test
    void deadlineExpiredBeforeFirstAttemptThrowsTimeoutWithoutTouchingAnything() {
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(Retryer.NO_RETRY);
        AtomicInteger attempts = new AtomicInteger();

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", 1, breaker, FakeLimiter.unlimited(), true, () -> {
                attempts.incrementAndGet();
                return ok();
            }));

        assertTrue(ex.retryable(), "timeout is a retryable class of failure");
        assertEquals(0, attempts.get());
        assertEquals(0, breaker.allowCalls);
    }

    @Test
    void deadlineDuringBackoffStopsInsteadOfParking() {
        // The backoff would outrun the budget: the loop must throw timeout
        // without sleeping a minute — deterministic, no real sleeps involved.
        FakeBreaker breaker = FakeBreaker.closed();
        ResiliencePolicy policy = policy(new FakeRetryer(10, 60_000));
        AtomicInteger attempts = new AtomicInteger();

        RpcException ex = assertThrows(RpcException.class,
            () -> policy.run("svc", DurationNanos.ms(5), breaker, FakeLimiter.unlimited(), true,
                () -> {
                    attempts.incrementAndGet();
                    throw connectFailure();
                }));

        assertTrue(ex.retryable());
        assertEquals(1, attempts.get(), "no retry past the deadline");
        assertEquals(1, breaker.failures);
    }

    // ==================== fakes ====================

    private static final class FakeBreaker implements CircuitBreaker {
        final State state;
        final boolean allow;
        int allowCalls;
        int failures;
        int successes;

        FakeBreaker(State state, boolean allow) {
            this.state = state;
            this.allow = allow;
        }

        static FakeBreaker closed() {
            return new FakeBreaker(State.CLOSED, true);
        }

        static FakeBreaker halfOpen() {
            return new FakeBreaker(State.HALF_OPEN, true);
        }

        static FakeBreaker open() {
            return new FakeBreaker(State.OPEN, false);
        }

        @Override
        public State state() {
            return state;
        }

        @Override
        public boolean allowRequest() {
            allowCalls++;
            return allow;
        }

        @Override
        public void onSuccess() {
            successes++;
        }

        @Override
        public void onFailure() {
            failures++;
        }

        @Override
        public void reset() {
        }
    }

    private static final class FakeLimiter implements RateLimiter {
        int permits;

        FakeLimiter(int permits) {
            this.permits = permits;
        }

        static FakeLimiter unlimited() {
            return new FakeLimiter(Integer.MAX_VALUE);
        }

        static FakeLimiter withPermits(int permits) {
            return new FakeLimiter(permits);
        }

        @Override
        public boolean tryAcquire() {
            if (permits > 0) {
                permits--;
                return true;
            }
            return false;
        }

        int permits() {
            return permits;
        }
    }

    private static final class FakeRetryer implements Retryer {
        final int maxRetries;
        final long backoff;

        FakeRetryer(int maxRetries, long backoff) {
            this.maxRetries = maxRetries;
            this.backoff = backoff;
        }

        @Override
        public boolean shouldRetry(int attempt, Throwable failure) {
            return attempt < maxRetries;
        }

        @Override
        public long backoffMillis(int attempt) {
            return backoff;
        }
    }

    /** Small helper so deadline arithmetic in tests reads as milliseconds. */
    private static final class DurationNanos {
        static long ms(long millis) {
            return millis * 1_000_000L;
        }
    }
}
