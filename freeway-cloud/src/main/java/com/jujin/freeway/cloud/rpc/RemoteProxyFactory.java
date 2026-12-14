package com.jujin.freeway.cloud.rpc;

import com.jujin.freeway.commons.util.Proxies;

import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Typed consumer client for a remote mapping: every interface method becomes
 * one {@code POST /rpc/{mapping}/{method}} call, with the arguments carried
 * positionally as a JSON array.
 *
 * <pre>{@code
 * binder.bind(UserApi.class).to(container -> RemoteProxyFactory
 *     .of(container.get(RemoteCaller.class))
 *     .withServiceId("user-service")   // discovery id of the serving instance
 *     .withMapping("user")             // call topic prefix the provider exported
 *     .build(UserApi.class));
 * }</pre>
 *
 * <p>Binding the client once at the composition root is the intended shape:
 * call sites stay {@code @Inject UserApi} and never learn whether the
 * implementation is in-process or remote — that decision belongs to the
 * composition (bind the built-in implementation, or this client), which is also
 * why the interface can be shared without the modules depending on each
 * other.</p>
 *
 * <p>Object methods ({@code toString}/{@code hashCode}/{@code equals}) are
 * answered locally and never dispatched. Remote failures surface unchanged:
 * {@link RpcException} for transport failures, with
 * {@link RemoteInvocationException} as its cause when the remote handler threw
 * a business failure. {@link #withTimeout(Duration)} bounds a call end to end,
 * retries included; without it the transport's configured request timeout
 * applies.</p>
 *
 * <p>Ambiguous transport outcomes (timeout, mid-flight I/O, 5xx) are replayed
 * only for operations the interface marks {@link Idempotent} — on the method
 * or on the whole interface. Unmarked operations fail after the first
 * ambiguous outcome, because the remote handler may already have applied it.
 * A method (or interface) may additionally carry {@link RemotePolicy} to
 * override the factory timeout and cap total attempts; the annotation selects
 * bounds only, while the client's Retryer/budget/breaker thresholds stay
 * shared.</p>
 */
public final class RemoteProxyFactory {

    private final RemoteCaller remote;
    private final String serviceId;
    private final String mapping;
    private final Duration timeout;

    private RemoteProxyFactory(
            RemoteCaller remote, String serviceId, String mapping, Duration timeout) {
        this.remote = remote;
        this.serviceId = serviceId;
        this.mapping = mapping;
        this.timeout = timeout;
    }

    /** Starts a client bound to a caller — the transport the framework wires. */
    public static RemoteProxyFactory of(RemoteCaller remote) {
        return new RemoteProxyFactory(
            Objects.requireNonNull(remote, "remote"), null, null, null);
    }

    /** Discovery id of the serving service. */
    public RemoteProxyFactory withServiceId(String serviceId) {
        return new RemoteProxyFactory(
            remote, Objects.requireNonNull(serviceId, "serviceId"), mapping, timeout);
    }

    /** Call-topic prefix the provider exported (e.g. {@code "user"}). */
    public RemoteProxyFactory withMapping(String mapping) {
        return new RemoteProxyFactory(
            remote, serviceId, Objects.requireNonNull(mapping, "mapping"), timeout);
    }

    /**
     * End-to-end deadline for every proxied call (all retries included).
     * Without it a call is bounded only by the transport's per-request
     * timeout — it can occupy a thread for request-timeout × attempts plus
     * backoff.
     *
     * <p>This is a wither: it returns a new factory and leaves this value
     * unchanged, matching the {@code withX} contract used across the API.</p>
     */
    public RemoteProxyFactory withTimeout(Duration timeout) {
        return new RemoteProxyFactory(remote, serviceId, mapping, timeout);
    }

    /** Builds the client. Validates the declaration up front. */
    public <T> T build(Class<T> api) {
        Objects.requireNonNull(api, "api");
        if (!api.isInterface()) {
            throw new IllegalArgumentException(
                "RemoteProxyFactory can only proxy interfaces: " + api.getName());
        }
        if (serviceId == null) {
            throw new IllegalStateException(
                "serviceId(...) is required — the remote target must be named");
        }
        if (mapping == null) {
            throw new IllegalStateException("mapping(...) is required");
        }
        Object proxy = Proxy.newProxyInstance(
            api.getClassLoader(), new Class<?>[]{api},
            (instance, method, args) -> dispatch(api, instance, method, args));
        return api.cast(proxy);
    }

    private Object dispatch(Class<?> api, Object proxy, Method method, Object[] args)
            throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            return Proxies.objectMethod(proxy, method, args,
                () -> getClass().getSimpleName()
                    + "{serviceId=" + serviceId + ", mapping=" + mapping + "}");
        }
        return remoteDispatch(api, method, args);
    }

    private Object remoteDispatch(Class<?> api, Method method, Object[] args) throws Throwable {
        // The consumer interface owns the replay-safety verdict: an @Idempotent
        // method (or interface) tells the resilience loop that ambiguous
        // outcomes may be replayed. Read reflectively per call — no scanning,
        // no wire change.
        boolean idempotent = method.isAnnotationPresent(Idempotent.class)
            || typeAnnotation(api, Idempotent.class) != null;
        // Per-method bounds, same lookup order: method, then interface.
        RemotePolicy policy = method.getAnnotation(RemotePolicy.class);
        if (policy == null) {
            policy = typeAnnotation(api, RemotePolicy.class);
        }
        Duration callTimeout = timeout;
        int maxAttempts = 0;
        if (policy != null) {
            if (policy.timeoutMillis() < 0 || policy.maxAttempts() < 0) {
                throw new IllegalArgumentException(
                    "@RemotePolicy on " + method + " must not use negative values");
            }
            if (policy.timeoutMillis() > 0) {
                callTimeout = Duration.ofMillis(policy.timeoutMillis());
            }
            maxAttempts = policy.maxAttempts();
        }
        // Failures keep their type: transport failures arrive as RpcException,
        // business failures as RemoteInvocationException.
        return remote.invokeTyped(serviceId, mapping, method.getName(), positionalArgs(method, args),
            method.getGenericReturnType(), callTimeout, idempotent, maxAttempts);
    }

    /**
     * Type-level annotations are not inherited through Java's interface
     * hierarchy ({@code @Inherited} applies to classes only), and a method
     * inherited from a superinterface reports that superinterface as its
     * declaring class. Search the proxied interface first, then its parents, so
     * an annotation on the interface the application built applies to every
     * method it exposes.
     */
    private static <A extends Annotation> A typeAnnotation(Class<?> api, Class<A> annotation) {
        A found = api.getAnnotation(annotation);
        if (found != null) {
            return found;
        }
        for (Class<?> parent : api.getInterfaces()) {
            A inherited = typeAnnotation(parent, annotation);
            if (inherited != null) {
                return inherited;
            }
        }
        return null;
    }

    private static List<Object> positionalArgs(Method method, Object[] args) {
        if (args == null) {
            return List.of();
        }
        List<Object> positional = Arrays.asList(args);
        if (!method.isVarArgs() || args[args.length - 1] == null) {
            return positional;
        }
        // The Java proxy receives one trailing array; the RPC server reads one slot per element.
        Object tail = args[args.length - 1];
        List<Object> flattened = new ArrayList<>(positional.subList(0, args.length - 1));
        for (int i = 0; i < Array.getLength(tail); i++) {
            flattened.add(Array.get(tail, i));
        }
        return flattened;
    }
}
