package com.jujin.freeway.cloud.observe;

import com.jujin.freeway.cloud.annotation.Local;
import com.jujin.freeway.cloud.observe.internal.TracingFilter;
import com.jujin.freeway.commons.metrics.Metrics;
import com.jujin.freeway.http.filter.HealthFilter;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.metrics.MetricsDefault;
import com.jujin.freeway.http.metrics.MetricsModule;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.annotation.Builtin;
import com.jujin.freeway.ioc.annotation.Marker;
import com.jujin.freeway.ioc.annotation.SubModule;

/**
 * IoC wiring for cloud tracing: {@link Tracer} → {@link TracerDefault}
 * (ScopedValue context + MDC display layer + span duration into
 * {@code tracer.span.duration}) and the inbound {@link TracingFilter}.
 *
 * <p>This module bundles {@link MetricsModule} (freeway-http), which owns the
 * in-memory {@link com.jujin.freeway.http.metrics.MetricsDefault} registry,
 * the primary {@link Metrics} binding, the
 * {@link com.jujin.freeway.http.metrics.MetricsSnapshot} export view and the
 * Prometheus-text {@code /metrics} route. Keeping the tracing layer here means
 * the cloud bundle still installs metrics + tracing together, while non-cloud
 * applications can install {@link MetricsModule} alone without depending on
 * {@code freeway-cloud}.
 *
 * <p><b>Replacing the registry.</b> The container accepts exactly one
 * {@code primary()} binding per type, so an external metrics backend cannot
 * add a second primary alongside this module (that is an
 * {@code AmbiguousBindingException} at first resolution). To use a backend,
 * place the modules you want individually instead of this bundle; the backend
 * binds {@code Metrics.class} as {@code primary()} and supplies its own
 * {@code /metrics} route (and its own export view, e.g. a
 * {@link com.jujin.freeway.http.metrics.MetricsSnapshot} binding) — nothing
 * in {@link MetricsModule} is auto-followed.
 */
@Marker(Builtin.class)
@SubModule(MetricsModule.class)
public final class ObserveModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        b.bind(Tracer.class)
            .to((Container container) -> new TracerDefault(container.get(Metrics.class)))
            .marker(Local.class);
        // The old cloud ObserveModule marked the local in-memory Metrics
        // binding @Local. The generic HTTP module cannot import a cloud
        // annotation, so the cloud bundle restores the marker as an alias that
        // resolves the same registry; @Local Metrics keeps selecting the
        // local registry when an adapter supplies the primary Metrics.
        b.bind(Metrics.class)
            .to((Container container) -> container.get(MetricsDefault.class))
            .marker(Local.class);
        // Inbound server spans: this module owns the Tracer, so the filter is
        // contributed here rather than by the context module (which must stay
        // installable without a tracer). The http probe path is resolved from
        // the bound HealthFilter when HttpModule is present — it is
        // configurable there — and falls back to the framework default when it
        // is not, so an observe-only install (no HttpModule) still starts.
        b.contribute(HttpFilter.class).addDeferred("freeway.cloud.tracing",
            container -> new TracingFilter(container.get(Tracer.class), healthPath(container)));
    }

    private static String healthPath(Container container) {
        return container.isActiveBindingMarked(HealthFilter.class)
            ? container.get(HealthFilter.class).healthPath()
            : HealthFilter.DEFAULT_PATH;
    }
}
