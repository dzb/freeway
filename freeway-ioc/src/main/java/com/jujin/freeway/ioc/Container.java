package com.jujin.freeway.ioc;

import com.jujin.freeway.ioc.extension.Extension;
import java.lang.annotation.Annotation;

/**
 * Service lookup container. Created by {@link Freeway#create(ModuleEx...)}.
 *
 * <p>Services are bound via {@link Binder#bind(Class)} in modules and resolved
 * by type (and optionally by id) at runtime.
 *
 * <p>Container is a framework boundary type — it is not injectable via
 * {@code @Inject}. Access it through:
 * <ul>
 *   <li>{@link Freeway#create(ModuleEx...)} — test and standalone usage</li>
 *   <li>{@link com.jujin.freeway.ioc.RuntimeHook#start(Container)} — lifecycle callbacks</li>
 *   <li>Provider lambdas via {@code binder.bind(X.class).to(container -> ...)}</li>
 * </ul>
 *
 * <p>Usage:
 * <pre>{@code
 * Container c = Freeway.create(binder -> {
 *     binder.bind(Greeter.class).to(GreeterImpl.class);
 * });
 * Greeter g = c.get(Greeter.class);
 * c.close();
 * }</pre>
 */
public interface Container extends AutoCloseable {

    /**
     * Returns a service by type. Requires a unique or primary binding.
     *
     * @param type the service type
     * @param <T>  the service type
     * @return the service instance
     * @throws MissingBindingException if no binding exists
     * @throws AmbiguousBindingException if multiple bindings exist and none
     *         is the unique primary (both extend {@link IllegalArgumentException})
     */
    <T> T get(Class<T> type);

    /**
     * Returns a named service by type and id.
     *
     * @param type the service type
     * @param id   the binding id
     * @param <T>  the service type
     * @return the service instance
     * @throws MissingBindingException if no binding matches
     * @throws AmbiguousBindingException if multiple bindings match
     */
    <T> T get(Class<T> type, String id);

    /**
     * Returns a service by type and marker annotations. The binding must
     * carry all the specified marker annotations (containsAll semantics).
     *
     * <pre>{@code
     *   // Define a marker annotation
     *   &#64;Retention(RUNTIME) &#64;Target({TYPE, PARAMETER, FIELD})
     *   public &#64;interface Fast {}
     *
     *   // Bind with marker
     *   binder.bind(Cache.class).to(FastCache.class).marker(Fast.class);
     *
     *   // Resolve by marker
     *   Cache cache = container.get(Cache.class, Fast.class);
     * }</pre>
     *
     * @param type    the service type
     * @param markers marker annotation classes to match
     * @param <T>     the service type
     * @return the service instance
     * @throws MissingBindingException if no binding matches
     * @throws AmbiguousBindingException if multiple bindings match and none
     *         is the unique primary
     */
    <T> T get(Class<T> type, Class<? extends Annotation>... markers);

    /**
     * Returns true when the binding that {@link #get(Class)} would resolve
     * carries every specified marker. Unlike {@code get(type, markers)},
     * this asks about the <em>selected</em> binding (unique or primary), not
     * about whether any marked binding exists — so an extension adapter that
     * overrides a local default with {@code .primary()} makes the local
     * marker query return false without realizing either implementation.
     *
     * @return false when no binding is registered; throws the same ambiguity
     *         failure {@code get(Class)} would when several bindings exist
     *         without a primary
     */
    <T> boolean isActiveBindingMarked(
        Class<T> type,
        Class<? extends Annotation>... markers
    );

    /**
     * Returns the extension point for the given entry type, providing access
     * to all contributed values of that type across all modules. Read it once
     * the store is complete (the final-build phase or later): a
     * container-created store refuses {@code all()}/{@code asMap()} while any
     * declared contribution of that type is still unpublished, so a
     * composition-time reader cannot freeze a partial view. ContributionStore
     * themselves are accepted only during composition — the store is sealed
     * once the container is built.
     *
     * @param entryType the extension point type (e.g. {@code Route.class})
     * @param <T>       the entry type
     * @return the extension handle
     */
    <T> Extension<T> extension(Class<T> entryType);

    /**
     * Creates an instance of the given type without registering it in the
     * container. The instance receives constructor injection and field
     * injection — it is {@code new} plus dependency resolution — but is not
     * cached, not managed, and will not be returned by future {@code get()}
     * calls.
     *
     * <p><b>No {@code @PostConstruct}.</b> Lifecycle callbacks are the managed
     * half of the container's contract, and this is the unmanaged half: a
     * {@code @PostConstruct} here would have no {@code @PreDestroy} to pair
     * with, since nothing tracks the instance for shutdown. Whatever it opened
     * — a connection, a registration, a thread — would never be released. Bind
     * the type instead if it needs lifecycle; that is what {@link #get} is for.
     * </p>
     *
     * <p>Note that {@code @Inject} and {@code @Symbol} still work here, and
     * are the reason to prefer this over a bare {@code new}: they resolve
     * against the container's bindings, so the instance is wired the same way
     * a managed one would be.
     * </p>
     *
     * @param type the implementation class to create
     * @param <T>  the instance type
     * @return a new, injected instance (caller owns the lifecycle)
     */
    <T> T create(Class<T> type);


    /**
     * Returns a metadata snapshot of the composition: module tree, registered
     * bindings and contribution ids/order. It never exposes service instances
     * or configuration values and never realizes a lazy service.
     *
     * <p>The snapshot is for diagnostics and tooling (including coding agents);
     * it is not a second lookup API. Call it while the container is open.</p>
     */
    RuntimeDescription describe();

    /**
     * Closes the container: runs {@code @PreDestroy} and {@code AutoCloseable}
     * on every realized singleton, then clears the caches. Idempotent —
     * repeated calls are no-ops.
     *
     * <p>{@code @PreDestroy} callbacks run while the container is draining,
     * so cleanup code may still resolve services via {@link #get(Class)} /
     * {@link #extension(Class)}. A service realized concurrently with close
     * after the container is sealed is still destroyed, but its callback
     * cannot resolve new services.</p>
     *
     * <p>Only <em>realized</em> singletons are cleaned up. A lazy proxy for an
     * interface binding that was never invoked is not instantiated at close,
     * so its target never receives {@code @PreDestroy} — instantiate the
     * service (or call a proxy method) if it must be destroyed explicitly.</p>
     */
    @Override
    void close();
}
