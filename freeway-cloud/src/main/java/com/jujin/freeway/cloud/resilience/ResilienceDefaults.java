package com.jujin.freeway.cloud.resilience;

import java.time.Duration;

/**
 * Default values and library fallbacks for the RPC resilience policies.
 *
 * <p>The defaults live with the generic policy implementations; the RPC config
 * table references them and the RPC client uses the factory methods as its
 * standalone fallback. That keeps the definition of a default in one place
 * without making the generic resilience package depend on RPC.
 */
public final class ResilienceDefaults {

    /** Maximum total attempts including the initial call (4 = 3 retries). */
    public static final int RETRY_MAX_ATTEMPTS_DEFAULT = 4;
    public static final long RETRY_BACKOFF_BASE_DEFAULT = 100;
    public static final long RETRY_BACKOFF_MAX_DEFAULT = 5000;
    public static final int RETRY_BUDGET_DEFAULT = 20;
    public static final int CB_FAILURE_THRESHOLD_DEFAULT = 5;
    public static final long CB_FAILURE_WINDOW_DEFAULT = 60;
    public static final long CB_OPEN_WINDOW_DEFAULT = 30;
    public static final double RATE_LIMIT_PER_SECOND_DEFAULT = 100;
    public static final int EJECTION_FAILURE_THRESHOLD_DEFAULT = 5;
    public static final long EJECTION_BASE_WINDOW_DEFAULT = 30;
    public static final long EJECTION_MAX_WINDOW_DEFAULT = 300;
    public static final int EJECTION_MAX_PERCENT_DEFAULT = 50;

    private ResilienceDefaults() {}

    public static Retryer retryer() {
        return RetryerDefault.withDefaults();
    }

    public static RetryBudget retryBudget() {
        return RetryBudgetDefault.withDefaults();
    }

    public static CircuitBreaker circuitBreaker() {
        return new CircuitBreakerDefault(
            CB_FAILURE_THRESHOLD_DEFAULT,
            Duration.ofSeconds(CB_FAILURE_WINDOW_DEFAULT),
            Duration.ofSeconds(CB_OPEN_WINDOW_DEFAULT));
    }
}
