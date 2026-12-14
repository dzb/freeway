package com.jujin.freeway.ioc.internal;

import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Binding;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.extension.Contribution;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Binding side of composition: walks the module tree, runs each module's
 * {@code bind}, registers its bindings so later modules see them. The
 * contribution side (DSL, deferral, drain, seal) lives in
 * {@link ContributionStore} — this class only delegates {@code contribute}
 * there.
 */
final class BinderImpl implements Binder {
    private static final Logger LOG = LoggerFactory.getLogger(BinderImpl.class);
    private final ContainerImpl container;
    private final ContributionStore contributions;
    private final List<BindingImpl<?>> pending = new ArrayList<>();
    /** The {@code @Marker} set of the module now binding — inherited by each of its bindings. */
    private Set<Class<?>> moduleMarkers = Set.of();
    /** Set when the module tree has finished binding; the binder is composition-only. */
    private volatile boolean closed;

    BinderImpl(ContainerImpl container, ContributionStore contributions) {
        this.container = Objects.requireNonNull(container, "container");
        this.contributions = Objects.requireNonNull(contributions, "contributions");
    }

    /**
     * Binds the composed tree: each module node is resolved (a class
     * declaration is instantiated here, not at composition) and the bindings
     * it declares are registered right after it, so later modules see earlier
     * ones. Deferred class contributions drain after every module has bound —
     * see {@link ContributionStore#constructEntries()} — so a contributed class may
     * depend on services from any module regardless of declaration order.
     */
    void load(ModuleNode tree) {
        try {
            for (ModuleNode node : tree.bindOrder()) {
                ModuleEx module = node.resolve();
                LOG.debug("Installing module: {}", module.name());
                moduleMarkers = MarkerIndex.extractModuleMarkers(module.getClass());
                module.bind(this);
                moduleMarkers = Set.of();
                flushPending();
            }
        } finally {
            moduleMarkers = Set.of();
            closed = true;
        }
    }

    @Override
    public <T> Binding<T> bind(Class<T> type) {
        requireComposition("bind()");
        BindingImpl<T> binding = new BindingImpl<>(container, type);
        if (!moduleMarkers.isEmpty()) {
            binding.addMarkers(moduleMarkers);
        }
        pending.add(binding);
        return binding;
    }

    /** Registers this module's declared bindings. Called after each module's
     *  {@code bind()} so later modules see earlier ones. */
    private void flushPending() {
        for (BindingImpl<?> binding : pending) {
            container.register(binding);
        }
        pending.clear();
    }

    @Override
    public <V> Contribution<V> contribute(Class<V> entryType) {
        requireComposition("contribute()");
        return contributions.contribute(entryType);
    }

    private void requireComposition(String op) {
        if (closed) {
            throw new IllegalStateException(
                "Binder is closed — " + op + " is accepted only while modules are binding, "
                    + "before the container is built"
            );
        }
    }

}
