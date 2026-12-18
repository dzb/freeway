package com.jujin.freeway.http.metrics;

import com.jujin.freeway.commons.metrics.Metrics;
import com.jujin.freeway.http.metrics.internal.MetricsHandler;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.annotation.Builtin;
import com.jujin.freeway.ioc.annotation.Marker;

/**
 * IoC wiring for the in-memory metrics registry and its Prometheus-text
 * export route at {@value #METRICS_PATH}. Installing this module binds
 * {@link MetricsDefault} under three roles: the concrete class (singleton),
 * the {@link Metrics} SPI (primary, overriding the container's built-in
 * {@code NoopMetrics}), and the {@link MetricsSnapshot} export view read by
 * the {@code /metrics} route — all three always point at the same registry,
 * so {@code HttpModule}'s framework counters reach the scrape endpoint.
 *
 * <p>This is the generic HTTP-side metrics module: it has no cloud or
 * tracing dependency, so non-cloud applications can install it without
 * pulling in {@code freeway-cloud}. The cloud {@code ObserveModule} bundles
 * it and adds tracing on top.
 *
 * <p><b>Replacing the registry.</b> The container accepts exactly one
 * {@code primary()} binding per type, so an external metrics backend cannot
 * add a second primary alongside this module (that is an
 * {@code AmbiguousBindingException} at first resolution). Leave this module
 * out of the composition instead; the backend binds {@code Metrics.class} as
 * {@code primary()} and supplies its own {@code /metrics} route (and its own
 * export view, e.g. a {@link MetricsSnapshot} binding) — nothing in this
 * module is auto-followed.
 */
@Marker(Builtin.class)
public final class MetricsModule implements ModuleEx {

    /** Scrape endpoint path — the one owner; {@code TracingFilter} skips it. */
    public static final String METRICS_PATH = "/metrics";

    @Override
    public void bind(Binder b) {
        // One module-owned registry, bound under every role: the concrete
        // singleton is the shared instance; the interface bindings delegate
        // to it, so counters recorded through the Metrics SPI and the text
        // exported by /metrics always observe the same registry.
        b.bind(MetricsDefault.class).to(MetricsDefault.class);
        b.bind(Metrics.class)
            .to((Container container) -> container.get(MetricsDefault.class))
            .primary();
        b.bind(MetricsSnapshot.class)
            .to((Container container) -> container.get(MetricsDefault.class));
        b.contribute(Route.class)
            .add("freeway.http.metrics", Route.get(METRICS_PATH, MetricsHandler.class));
    }
}
