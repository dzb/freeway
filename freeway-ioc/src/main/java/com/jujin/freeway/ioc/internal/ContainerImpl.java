package com.jujin.freeway.ioc.internal;

import com.jujin.freeway.commons.bean.BeanConstructor;
import com.jujin.freeway.commons.bean.BeanIntrospector;
import com.jujin.freeway.commons.coercion.CoerceRule;
import com.jujin.freeway.commons.coercion.Coercer;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.commons.json.JsonCodec;
import com.jujin.freeway.commons.json.JsonCodecDefault;
import com.jujin.freeway.commons.metrics.Metrics;
import com.jujin.freeway.commons.metrics.NoopMetrics;
import com.jujin.freeway.commons.scoped.ScopedCache;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.LoggerSource;
import com.jujin.freeway.ioc.MissingBindingException;
import com.jujin.freeway.ioc.ModuleDeclaration;
import com.jujin.freeway.ioc.RuntimeDescription;
import com.jujin.freeway.ioc.ScopeBoundary;
import com.jujin.freeway.ioc.annotation.Builtin;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.extension.Extension;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Default {@link Container} implementation: bindings, markers, extensions, scopes, and lifecycle. */
public final class ContainerImpl implements Container {

    private static final Logger LOG = LoggerFactory.getLogger(ContainerImpl.class);

    private volatile boolean closed;
    /** Elects the one close pass; never held across lifecycle callbacks. */
    private final Object closeLock = new Object();
    /** True while the elected close pass is in progress; guarded by closeLock. */
    private boolean closing;
    /** Instances already torn down when their initialization failed. */
    private final Set<Object> destroyedOnFailure =
        Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
    /**
     * False until the composition constructor returns. The failure-cleanup
     * identity set is only needed while composition can still take a snapshot
     * of constructed contributions and realized targets; after that, a failed
     * lazy or prototype realization is not reachable by any collector and must
     * not be retained until close().
     */
    private boolean compositionComplete;
    private final BindingIndex bindingIndex = new BindingIndex();
    private final MarkerIndex markerIndex = new MarkerIndex();
    private final CoercerDefault coercer;
    private final InjectionResolver injectResolver;
    private final ServiceRuntime serviceRuntime;
    private final Shutdown shutdown;
    /** The composition this container bound — see {@link #moduleTree()}. */
    private final ModuleNode moduleTree;
    /** The contribution side of composition: DSL, stores, deferral, seal. */
    private final ContributionStore contributions;

    /**
     * Instances post-constructed during the realize operation currently running
     * on this thread, by identity — non-null only between a realize's entry and
     * exit.
     *
     * <p>Scoped to the realize call, not to the container, and that scope is the
     * point. "Already initialized" is not derivable from the instance, and the
     * one place the question legitimately arises is realization: a provider is
     * handed the container and {@code create(Class)} is a documented way to get
     * an injected instance, so {@code to(c -> c.create(Impl.class))} returns
     * something already initialized, and the binding then materializes it. Two
     * correct steps in a row, and {@code @PostConstruct} twice between them.
     * </p>
     *
     * <p>Deliberately NOT a container-lifetime set. {@link #create(Class)} is
     * the caller-owned path — the caller owns the lifecycle, so the container
     * must not retain those instances, and a strong per-instance set would pin
     * every object the application ever built through it. Clearing on realize
     * exit holds each reference for one realization and no longer.
     * </p>
     *
     * <p>A stack, not a single slot: a provider may itself resolve services
     * (a nested realize), and the outer one still needs its own record when it
     * resumes. Identity, not equality — two equal beans are two beans, and
     * calling {@code equals} on an uninitialized one is a hazard.
     * </p>
     */
    private final ThreadLocal<Set<Object>> realizing = new ThreadLocal<>();

    /**
     * Builds a container over the given modules by declaring them to the module tree — the entry
     * {@link com.jujin.freeway.ioc.Freeway} delegates to, so the tree type itself stays internal.
     * This is the assembling side of the entry ladder: a declaration list becomes module nodes
     * here, and {@link ModuleNode} stays structure and invariants.
     */
    public static Container of(ModuleDeclaration... declarations) {
        return new ContainerImpl(ModuleNode.app(
            ModuleNode.DEFAULT_APP_NAME, nodes(declarations)));
    }

    /**
     * Same, with the composition root named — what the startup log and
     * composition errors show as the application line. Presentation only: the
     * name carries no identity (the container's bindings do not depend on it).
     */
    public static Container of(String name, ModuleDeclaration... declarations) {
        return new ContainerImpl(ModuleNode.app(name, nodes(declarations)));
    }

    /**
     * A container with no modules: nothing is bound. Not {@code of()} — a bare
     * {@code of()} is ambiguous between the two varargs declaration kinds, so this
     * is the arity-0 spelling of "empty", and {@link com.jujin.freeway.ioc.Freeway#create()}
     * is its only caller.
     */
    public static Container empty() {
        return new ContainerImpl(ModuleNode.app(ModuleNode.DEFAULT_APP_NAME));
    }

    /** One node per declaration; a null array is the empty declaration list. */
    private static ModuleNode[] nodes(ModuleDeclaration... declarations) {
        ModuleDeclaration[] declared =
            declarations == null ? new ModuleDeclaration[0] : declarations;
        ModuleNode[] nodes = new ModuleNode[declared.length];
        for (int i = 0; i < declared.length; i++) {
            nodes[i] = ModuleNode.of(
                Objects.requireNonNull(declared[i], "module declaration"));
        }
        return nodes;
    }

    ContainerImpl(ModuleNode moduleTree) {
        this.moduleTree = Objects.requireNonNull(moduleTree, "moduleTree");
        this.coercer = new CoercerDefault();
        this.contributions = new ContributionStore(
            this, coercer, Set.of(SymbolProvider.class, CoerceRule.class));
        this.injectResolver = new InjectionResolver(this);
        this.serviceRuntime = new ServiceRuntime(this);
        this.shutdown = new Shutdown(serviceRuntime.targets(), contributions::constructedTargets);
        // The chain's coercer lets one-step resolve(spec) parse coercer-backed
        // types (Duration, user rules) — no two-step idiom anywhere. It is the
        // container's own instance, so a contributed CoerceRule reaches the
        // source's resolve(SymbolSpec) as well. Contributed tiers flow into
        // the chain live through the extension store — no install/replay step,
        // and a module that replaces the source hands the same view to its
        // replacement (see SymbolSource.of).
        SymbolSource symbolSource = SymbolSource.of(
            coercer,
            () -> contributions.extension(SymbolProvider.class).all(),
            SymbolProvider.systemProperties()
        );
        registerBuiltin(SymbolSource.class, c -> symbolSource, "SymbolSource");
        registerBuiltin(Metrics.class, c -> NoopMetrics.INSTANCE, "Metrics");
        registerBuiltin(Coercer.class, c -> coercer, "Coercer");
        // JSON is a base capability, not an HTTP feature: cloud RPC/events and
        // any future module may resolve it without installing HttpModule. The
        // codec reads the container's Coercer, so a substituted coercer still
        // governs every decode; a substituted JsonCodec with .primary() wins.
        registerBuiltin(JsonCodec.class,
            c -> new JsonCodecDefault(c.get(Coercer.class)), "JsonCodec");
        registerBuiltin(LoggerSource.class, c -> LoggerSourceDefault.INSTANCE, "LoggerSource");
        registerBuiltin(ScopeBoundary.class, c -> this::scopedWithin, "ScopeBoundary");
        // The bus realizes on first resolution — always after every module has
        // bound — so a module-supplied primary Metrics observes its counters
        // instead of the bus freezing the pre-load NoopMetrics builtin. Its
        // close is deferred past every lifecycle callback (see Shutdown); a bus
        // that was never resolved has nothing to close.
        registerBuiltin(EventBus.class, EventBus::create, "EventBus");
        // Composition and final build are separate acts. The config layer is
        // constructed, published and initialized first, because its providers
        // and rules must be final before any consumer is constructed. Every
        // remaining contribution is then constructed and published; only after
        // that seal do its field injection and @PostConstruct run. A service
        // realized from a field-injection chain therefore sees the complete
        // extension view, never the prefix that happened to be drained.
        try {
            new BinderImpl(this, contributions).load(moduleTree);
            contributions.constructConfig();
            contributions.initializeConfig();
            contributions.constructEntries();
            contributions.seal();
            contributions.initializeEntries();
        } catch (RuntimeException | Error ex) {
            destroyCompositionFailure(ex);
            throw ex;
        }
        compositionComplete = true;
        destroyedOnFailure.clear();
        LOG.info("Loaded {} module(s):\n{}", moduleTree.bindOrder().size(), moduleTree.render());
    }

    /**
     * Composition failed before the container was handed to its caller. Tear
     * down every instance the container had already constructed or realized so
     * a failed startup does not leak resources; an instance whose own
     * initialization failure was already cleaned up is skipped by identity.
     */
    private void destroyCompositionFailure(Throwable primary) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int rounds = 0;
        while (rounds++ < MAX_CLEANUP_ROUNDS) {
            List<Object> candidates = new ArrayList<>(contributions.constructedTargets());
            candidates.addAll(serviceRuntime.targets().values());
            boolean drained = false;
            for (Object target : candidates) {
                if (target == null || seen.contains(target)
                        || destroyedOnFailure.contains(target)) {
                    continue;
                }
                seen.add(target);
                drained = true;
                Shutdown.destroyFailedInitialization(target, primary);
            }
            if (!drained) {
                return;
            }
        }
        LOG.warn("Composition failure cleanup stopped after {} rounds; "
            + "a cleanup callback kept constructing services", MAX_CLEANUP_ROUNDS);
    }

    /** Upper bound for cleanup callbacks that keep realizing fresh services. */
    private static final int MAX_CLEANUP_ROUNDS = 64;

    BindingIndex bindingIndex() {
        return bindingIndex;
    }

    MarkerIndex markerIndex() {
        return markerIndex;
    }

    /** The composition this container bound — package-visible to the internal structure tests. */
    ModuleNode moduleTree() {
        return moduleTree;
    }

    @Override
    public RuntimeDescription describe() {
        requireOpen();
        return new RuntimeDescription(
            moduleTree.name(),
            moduleTree.describeModules(),
            bindingIndex.describe(),
            contributions.describe()
        );
    }

    @Override
    public <T> Extension<T> extension(Class<T> entryType) {
        requireOpen();
        return contributions.extension(entryType);
    }

    /**
     * A framework service, realized on first resolution through the standard
     * singleton path (target cache, shutdown lifecycle) like any module
     * binding, and marked {@link Builtin} so an injection point can insist on
     * it even when a module overrides the type with {@code .primary()}.
     */
    private <T> void registerBuiltin(Class<T> type, Function<Container, T> factory, String id) {
        BindingImpl<T> binding = new BindingImpl<>(this, type);
        binding.id(id).to(factory);
        binding.addMarkers(Set.of(Builtin.class));
        register(binding);
    }

    private <T> T scopedWithin(Supplier<T> work) {
        requireOpen();
        return ScopedCache.within(work);
    }

    @Override
    public <T> T create(Class<T> type) {
        // Caller-owned instance: no binding, no scope, no lifecycle — the
        // owner parameter stays null and scope validation falls back to the
        // type heuristic (see InjectionResolver). This is `new` plus dependency
        // resolution: constructor args and @Inject fields are satisfied, and
        // nothing else. @PostConstruct belongs to the managed half of the
        // lifecycle, which this path is not part of — see the javadoc on
        // Container.create.
        requireOpen();
        try {
            T value = constructInstance(type, null);
            injectResolver.injectFields(value, null);
            return value;
        } catch (Exception ex) {
            throw new RuntimeException("Unable to instantiate " + type.getName(), ex);
        }
    }

    /** The realization closed re-check reads this; see {@link ServiceRuntime}. */
    boolean isClosed() {
        return closed;
    }

    /**
     * Pre-composition guard shared by every resolution entry point — the
     * closed flag is volatile, so the check needs no lock.
     */
    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Container is closed");
        }
    }

    @Override
    public void close() {
        // Idempotent: repeated close() must not re-run shutdown or PreDestroy
        // on services that were already released. The closed flag is set only
        // AFTER the first drain so @PreDestroy callbacks may still look services
        // up via get()/extension() while the container is draining.
        if (closed) {
            return;
        }
        synchronized (closeLock) {
            if (closed || closing) {
                return;
            }
            closing = true;
        }
        try {
            LOG.debug("Container closing — {} module(s) loaded", moduleTree.bindOrder().size());
            // The EventBus is closed only after every lifecycle callback has
            // run (Shutdown defers it), so @PreDestroy code may still publish
            // during the drain without the bus rejecting it. The realize lock
            // is deliberately NOT held across this drain: user callbacks may
            // join worker threads that realize services, and holding it there
            // would deadlock. Realization during the drain is handled by the
            // re-snapshot loop; realization after close is rejected inside
            // realize() (it re-checks the closed flag under the lock).
            RuntimeException drained = shutdown.drainMain();
            // Sealing is three steps, and the middle one is outside the realize
            // lock on purpose: the flag goes up under it (so no realization can
            // publish into the caches about to be cleared), the final drain —
            // user callbacks — runs unlocked, then the caches are cleared.
            // See ServiceRuntime#seal for why the drain must not hold that lock.
            RuntimeException failure = serviceRuntime.seal(
                () -> closed = true,
                () -> {
                    RuntimeException finalDrain = shutdown.drainRemaining(drained);
                    // Only now may the buses close: the final drain's callbacks
                    // could still publish (see Shutdown.closeBuses).
                    RuntimeException buses = shutdown.closeBuses();
                    if (finalDrain == null) {
                        return buses;
                    }
                    if (buses != null) {
                        finalDrain.addSuppressed(buses);
                    }
                    return finalDrain;
                }
            );
            bindingIndex.clear();
            markerIndex.clear();
            coercer.clearRules();
            contributions.clear();
            shutdown.clear();
            destroyedOnFailure.clear();
            if (failure != null) {
                LOG.error("Container close failed", failure);
                throw failure;
            }
            LOG.info("Container closed — {} module(s) unloaded", moduleTree.bindOrder().size());
        } finally {
            synchronized (closeLock) {
                closing = false;
            }
        }
    }

    /**
     * Missing-binding failure that reports a raced {@link #close()} as the
     * sealed state instead: a lookup that passed {@link #requireOpen()} may
     * still race the index clear, and a misleading "missing service" would
     * point users at composition rather than shutdown. Callers throw the
     * returned exception so the failure path stays explicit.
     */
    private RuntimeException missingOrClosed(String message) {
        if (closed) {
            return new IllegalStateException("Container is closed");
        }
        return new MissingBindingException(message);
    }

    @Override
    public <T> T get(Class<T> type) {
        requireOpen();
        BindingImpl<T> binding = bindingIndex.findUnique(type);
        if (binding == null) {
            throw missingOrClosed("No service registered for type " + type.getName());
        }
        return serviceRuntime.get(binding);
    }

    @Override
    public <T> T get(Class<T> type, String id) {
        requireOpen();
        if (id == null) {
            throw new IllegalArgumentException(
                "Service id must not be null for type " + type.getName()
            );
        }
        BindingImpl<T> binding = bindingIndex.find(type, ServiceKey.normalize(id));
        if (binding == null) {
            throw missingOrClosed(
                "No service registered for type " + type.getName() + " and id " + id
            );
        }
        return serviceRuntime.get(binding);
    }

    @Override
    public <T> T get(Class<T> type, Class<? extends Annotation>... markers) {
        requireOpen();
        if (markers == null || markers.length == 0) {
            return get(type);
        }
        BindingImpl<T> binding = markerIndex.findByMarker(type, markers);
        if (binding == null) {
            throw missingOrClosed(
                    "No service registered for type " + type.getName()
                            + " with markers " + Arrays.toString(markers)
            );
        }
        return serviceRuntime.get(binding);
    }

    @Override
    public <T> boolean isActiveBindingMarked(
        Class<T> type,
        Class<? extends Annotation>... markers
    ) {
        requireOpen();
        BindingImpl<T> binding = bindingIndex.findUnique(type);
        if (binding == null) {
            return false;
        }
        if (markers == null || markers.length == 0) {
            return true;
        }
        return binding.markers().containsAll(java.util.Arrays.asList(markers));
    }

    /**
     * Registers a binding flushed by its module and seals it: the handle is
     * spent — any later {@code id}/{@code marker}/{@code to}/{@code scope}/
     * {@code primary}/{@code advise} call on it fails instead of mutating a
     * live container.
     */
    <T> void register(BindingImpl<T> binding) {
        // A self-bound concrete type carries its implementation class in the
        // binding itself, so extract its class-declared markers here — the same
        // set {@code .to(Impl)} puts on an interface-keyed binding. Without
        // this, the two spellings of one binding disagreed about @Primary and
        // about the @NotThreadSafe rejection (bind(Concrete) silently kept
        // neither).
        if (binding.isSelfBound()) {
            binding.addMarkers(MarkerIndex.extractClassMarkers(binding.type()));
        }
        bindingIndex.register(binding);
        markerIndex.sync(binding);
        binding.seal();
    }

    /**
     * Constructor injection only — no field injection, no @PostConstruct.
     * Constructor selection and argument resolution go through the same
     * {@code @Inject} rules as every other realization path.
     */
    <T> T constructInstance(Class<T> type, BindingImpl<?> owner) throws NoSuchMethodException {
        // Reject an injection annotation on a method parameter BEFORE the
        // constructor runs: the class is not injectable at all, and a
        // constructor that opens a connection or starts a thread must not get
        // to do that for an instance the container will refuse to build.
        injectResolver.rejectMethodParameterInjections(type);
        injectResolver.rejectUnsupportedFieldInjections(type);
        BeanConstructor constructor = BeanIntrospector.selectConstructor(type, Inject.class);
        Object[] args = injectResolver.resolveArguments(owner, type, constructor.parameters());
        return type.cast(constructor.newInstance(args));
    }

    /**
     * Field injection, then {@code @PostConstruct} — the latter at most once
     * per instance per realization.
     *
     * <p>The one-shot rule is what keeps {@code @PostConstruct} paired with a
     * {@code @PreDestroy}. Only a realized binding gets both: the binding's
     * instance is in the service caches, so {@link Shutdown} walks it at
     * {@code close()}. An instance the caller built through {@link
     * #create(Class)} is in no cache and therefore gets no {@code @PreDestroy}
     * — which is exactly why that path does not post-construct at all, and
     * why the guarantee is scoped to a realization rather than to the
     * container.
     * </p>
     *
     * <p>Field injection stays unconditional for a fresh instance: it is
     * assignment, so re-running it is harmless, and skipping it would be a
     * real behaviour change for a caller that re-initializes on purpose. Only
     * {@code @PostConstruct} is guarded, because only it is a one-shot side
     * effect (opening a connection, registering a callback, starting a
     * thread).
     * </p>
     *
     * <p>An instance already published as a singleton target (for example a
     * provider returning {@code c.get(Impl.class)}) or already initialized as
     * a contribution is skipped entirely: it has one lifecycle, and
     * re-injecting or post-constructing it again would double the callback
     * while {@link Shutdown} still destroys the identity once.
     * </p>
     */
    void initialize(Object instance, BindingImpl<?> owner) {
        // A provider may return an instance this container already realized
        // (c -> c.get(Impl.class)) or a contribution it already initialized.
        // That instance owns one lifecycle: re-running field injection and
        // @PostConstruct would double the callback while Shutdown still
        // destroys the identity once.
        if (serviceRuntime.ownsTarget(instance) || contributions.ownsInitialized(instance)) {
            return;
        }
        if (contributions.initializationFailed(instance)) {
            throw new IllegalStateException(
                "Service " + instance.getClass().getName()
                    + " failed initialization and was already torn down");
        }
        boolean contribution = contributions.ownsContribution(instance);
        if (contribution && !contributions.claimInitialized(instance)) {
            return;
        }
        try {
            injectResolver.injectFields(instance, owner);
            if (claimPostConstruct(instance)) {
                Lifecycle.invokePostConstruct(instance);
            }
        } catch (RuntimeException | Error ex) {
            if (contribution) {
                contributions.unclaimInitialized(instance);
                // A contribution whose initialization was already claimed and
                // failed must not be initialized (and destroyed) a second time
                // when the deferred drain reaches its entry later.
                if (!serviceRuntime.ownsTarget(instance)
                        && !contributions.ownsInitialized(instance)) {
                    contributions.markInitializationFailed(instance);
                }
            }
            // The instance exists and came from construction, so the container
            // owns it from this point even though initialization did not finish
            // and it will never be published or cached. Tear it down once; the
            // teardown's own failures are suppressed under this one. A provider
            // that aliases an already-published singleton leaves that live
            // target with its existing owner — a failed second realization must
            // not close the object another binding is still serving.
            if (!serviceRuntime.ownsTarget(instance) && !contributions.ownsInitialized(instance)) {
                Shutdown.destroyFailedInitialization(instance, ex);
                if (!compositionComplete) {
                    destroyedOnFailure.add(instance);
                }
            }
            throw ex;
        }
    }

    /**
     * Records the instance as post-constructed in the current realize scope
     * and reports whether this call is the one that gets to run the callback.
     *
     * <p>Two callers share this: {@link #initialize} on the realize path, and
     * {@link #postConstruct} for contributions. Both may legitimately meet the
     * same instance — a contribution built from a provider that itself
     * contributed, say — and the second one must not fire the callback again.
     * </p>
     *
     * <p>Outside a realize there is nothing to deduplicate against, so the
     * answer is always yes.
     * </p>
     *
     * <p>Thread-local by design. Two threads realizing different bindings must
     * not see each other's records, and no lock is held here. Nested realizes
     * on the same thread share the outermost scope's set: a provider that
     * resolves a prototype and returns that same instance for its own binding
     * must not post-construct it a second time when the outer realization
     * finishes. A different thread never shares this.
     * </p>
     */
    private boolean claimPostConstruct(Object instance) {
        Set<Object> scope = realizing.get();
        return scope == null || scope.add(instance);
    }

    /**
     * Opens (or joins) a realize scope, returning the previous one for
     * {@link #exitRealize} — or {@code null} at the outermost level. The
     * returned value is the caller's to restore; nested realizations join the
     * existing set so the one-shot claim spans the whole outer realization.
     */
    Set<Object> enterRealize() {
        Set<Object> previous = realizing.get();
        if (previous == null) {
            realizing.set(Collections.newSetFromMap(new IdentityHashMap<>()));
        }
        return previous;
    }

    /** Closes the scope opened by {@link #enterRealize}, restoring its parent. */
    void exitRealize(Set<Object> previous) {
        if (previous == null) {
            realizing.remove();
        } else {
            realizing.set(previous);
        }
    }
}
