package com.jujin.freeway.cloud.rpc;

import com.jujin.freeway.cloud.CloudKeys;
import com.jujin.freeway.cloud.CloudHookIds;
import com.jujin.freeway.cloud.annotation.Local;
import com.jujin.freeway.cloud.resilience.CircuitBreaker;
import com.jujin.freeway.cloud.resilience.CircuitBreakerDefault;
import com.jujin.freeway.cloud.resilience.RateLimiter;
import com.jujin.freeway.cloud.resilience.RateLimiterDefault;
import com.jujin.freeway.cloud.resilience.RetryBudget;
import com.jujin.freeway.cloud.resilience.RetryBudgetDefault;
import com.jujin.freeway.cloud.resilience.Retryer;
import com.jujin.freeway.cloud.resilience.RetryerDefault;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.symbol.KnownKeys;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Builtin;
import com.jujin.freeway.ioc.annotation.Marker;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import com.jujin.freeway.ioc.symbol.SymbolSpec;

import java.time.Duration;
import java.util.function.Function;


/**
 * IoC wiring for resilience: {@link Retryer} / {@link CircuitBreaker} /
 * {@link RateLimiter} defaults, configured from {@code freeway.cloud.rpc.*}
 * keys ({@code @Local} marker). The aggregate switch
 * {@code freeway.cloud.rpc.resilience = auto | off} gates the whole bundle:
 * {@code auto} (default) lets the fine-grained keys govern; {@code off} binds
 * the inert set ({@code NO_RETRY} / {@code NOOP} / {@code UNLIMITED}) and
 * ignores every fine-grained key — a kill switch for mesh takeover and
 * diagnosis, never a silent default. The {@code RpcHttpClient}
 * layer applies the bound pieces uniformly; Advisor-based weaving for local
 * services is a later, optional addition.
 */
@Marker(Builtin.class)
public final class ResilienceModule implements ModuleEx {

    // Key, type and default declared once per key; the symbol chain resolves
    // the raw value and the spec post-processes it. Defaults come from the
    // shared ConfigKeys sources so the config layer and the library
    // fallback (RpcHttpClientDefault) cannot drift apart.
    /**
     * Aggregate mode: auto = fine-grained keys govern; off = kill switch that
     * disables retry, breaker and limiter as one explicit switch and ignores
     * the fine-grained rpc.* resilience keys.
     */
    private static final SymbolSpec<String> RESILIENCE_MODE = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_RESILIENCE, String.class,
        RpcModule.ConfigKeys.RPC_RESILIENCE_AUTO, Function.identity());
    private static final SymbolSpec<Integer> RETRY_MAX_ATTEMPTS = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_RETRY_MAX_ATTEMPTS, Integer.class,
        RpcModule.ConfigKeys.RPC_RETRY_MAX_ATTEMPTS_DEFAULT, Integer::parseInt);
    private static final SymbolSpec<Long> RETRY_BACKOFF_BASE = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_RETRY_BACKOFF_BASE, Long.class,
        RpcModule.ConfigKeys.RPC_RETRY_BACKOFF_BASE_DEFAULT, Long::parseLong);
    private static final SymbolSpec<Long> RETRY_BACKOFF_MAX = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_RETRY_BACKOFF_MAX, Long.class,
        RpcModule.ConfigKeys.RPC_RETRY_BACKOFF_MAX_DEFAULT, Long::parseLong);
    private static final SymbolSpec<Integer> RETRY_BUDGET = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_RETRY_BUDGET, Integer.class,
        RpcModule.ConfigKeys.RPC_RETRY_BUDGET_DEFAULT, Integer::parseInt);
    private static final SymbolSpec<Boolean> CB_ENABLED = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_CB_ENABLED, Boolean.class, true);
    private static final SymbolSpec<Integer> CB_FAILURE_THRESHOLD = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_CB_FAILURE_THRESHOLD, Integer.class,
        RpcModule.ConfigKeys.RPC_CB_FAILURE_THRESHOLD_DEFAULT, Integer::parseInt);
    private static final SymbolSpec<Long> CB_FAILURE_WINDOW = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_CB_FAILURE_WINDOW, Long.class,
        RpcModule.ConfigKeys.RPC_CB_FAILURE_WINDOW_DEFAULT, Long::parseLong);
    private static final SymbolSpec<Long> CB_OPEN_WINDOW = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_CB_OPEN_WINDOW, Long.class,
        RpcModule.ConfigKeys.RPC_CB_OPEN_WINDOW_DEFAULT, Long::parseLong);
    private static final SymbolSpec<Boolean> RATE_LIMIT_ENABLED = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_RATE_LIMIT_ENABLED, Boolean.class, false);
    private static final SymbolSpec<Double> RATE_LIMIT_PER_SECOND = SymbolSpec.of(
        RpcModule.ConfigKeys.RPC_RATE_LIMIT_PER_SECOND, Double.class,
        RpcModule.ConfigKeys.RPC_RATE_LIMIT_PER_SECOND_DEFAULT, Double::parseDouble);

    @Override
    public void bind(Binder b) {
        b.contribute(KnownKeys.class)
            .add(KnownKeys.of(RpcModule.ConfigKeys.class, CloudKeys.PREFIX,
                CloudKeys.APP_PREFIX));
        // Fail startup on an invalid aggregate mode — the binder lambdas run
        // lazily behind the container's proxies, so without this hook a typo
        // would surface at the first RPC call instead of at startup.
        b.contribute(RuntimeHook.class)
            .add(CloudHookIds.RESILIENCE,
                ResilienceModule::validateStartup)
            ;

        b.bind(Retryer.class)
            .to((Container container) -> {
                SymbolSource symbols = container.get(SymbolSource.class);
                if (mode(symbols) == Mode.OFF) {
                    return Retryer.NO_RETRY;
                }
                int maxAttempts = resolveMaxAttempts(symbols);
                return new RetryerDefault(
                    maxAttempts - 1,
                    symbols.resolve(RETRY_BACKOFF_BASE),
                    symbols.resolve(RETRY_BACKOFF_MAX));
            })
            .marker(Local.class)
            ;

        b.bind(RetryBudget.class)
            .to((Container container) -> {
                SymbolSource symbols = container.get(SymbolSource.class);
                if (mode(symbols) == Mode.OFF) {
                    return RetryBudget.NO_LIMIT;
                }
                int capacity = symbols.resolve(RETRY_BUDGET);
                return capacity <= 0
                    ? RetryBudget.NO_LIMIT
                    : new RetryBudgetDefault(capacity);
            })
            .marker(Local.class)
            ;

        b.bind(CircuitBreaker.class)
            .to((Container container) -> {
                SymbolSource symbols = container.get(SymbolSource.class);
                if (mode(symbols) == Mode.OFF) {
                    return CircuitBreaker.NOOP;
                }
                if (!symbols.resolve(CB_ENABLED)) {
                    return CircuitBreaker.NOOP;
                }
                return new CircuitBreakerDefault(
                    symbols.resolve(CB_FAILURE_THRESHOLD),
                    Duration.ofSeconds(symbols.resolve(CB_FAILURE_WINDOW)),
                    Duration.ofSeconds(symbols.resolve(CB_OPEN_WINDOW)));
            })
            .marker(Local.class)
            ;

        b.bind(RateLimiter.class)
            .to((Container container) -> {
                SymbolSource symbols = container.get(SymbolSource.class);
                if (mode(symbols) == Mode.OFF) {
                    return RateLimiter.UNLIMITED;
                }
                return symbols.resolve(RATE_LIMIT_ENABLED)
                    ? new RateLimiterDefault(symbols.resolve(RATE_LIMIT_PER_SECOND))
                    : RateLimiter.UNLIMITED;
            })
            .marker(Local.class)
            ;
    }

    /** The aggregate mode, validated eagerly: an unknown value fails startup
     *  with the key name instead of degrading silently. */
    private static Mode mode(SymbolSource symbols) {
        return SymbolSpec.mode(RpcModule.ConfigKeys.RPC_RESILIENCE,
            symbols.resolve(RESILIENCE_MODE), BY_TOKEN, Mode.AUTO);
    }

    /** Validates the fine-grained retry bound at startup unless resilience is off. */
    private static void validateStartup(Container container) {
        SymbolSource symbols = container.get(SymbolSource.class);
        if (mode(symbols) != Mode.OFF) {
            resolveMaxAttempts(symbols);
        }
    }

    /**
     * The config value counts total attempts including the first, matching
     * {@code @RemotePolicy.maxAttempts}; {@code RetryerDefault} takes retries,
     * so the conversion happens only at this boundary.
     */
    private static int resolveMaxAttempts(SymbolSource symbols) {
        int maxAttempts = symbols.resolve(RETRY_MAX_ATTEMPTS);
        if (maxAttempts < 1) {
            throw new IllegalArgumentException(
                RpcModule.ConfigKeys.RPC_RETRY_MAX_ATTEMPTS
                    + " must be >= 1 (total attempts including the first): "
                    + maxAttempts);
        }
        return maxAttempts;
    }

    private static final java.util.Map<String, Mode> BY_TOKEN = java.util.Map.of(
        RpcModule.ConfigKeys.RPC_RESILIENCE_AUTO, Mode.AUTO,
        RpcModule.ConfigKeys.RPC_RESILIENCE_OFF, Mode.OFF);

    private enum Mode { AUTO, OFF }
}
