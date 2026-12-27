package com.jujin.freeway.http.metrics;

import com.jujin.freeway.commons.metrics.Metrics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * In-memory {@link Metrics}: counters (LongAdder), timers (count + total
 * nanos), gauges (read on demand). Snapshots feed the Prometheus-text
 * {@code /metrics} route.
 *
 * <p>Names are the metric's identity; labels are bounded dimensions on that
 * identity. An unlabeled read ({@link #counter(String)}) and a labeled write
 * ({@link #counter(String, Map)}) are different series, so a backend that
 * ignores labels still records its aggregate while this registry keeps the
 * dimensions apart.
 */
public final class MetricsDefault implements Metrics, MetricsSnapshot {

    /** Default cap on distinct name+label meter sets in one registry. */
    public static final int DEFAULT_MAX_SERIES = 10_000;

    private static final int MAX_LABELS = 16;

    private final int maxSeries;
    /** Every admitted name+label set, across meter types. */
    private final java.util.Set<Key> admitted = ConcurrentHashMap.newKeySet();
    /**
     * Serializes first-time admission and meter registration. The admitted set
     * itself is lock-free for existing meters; holding one lock across
     * admission, collision checks and data-cache insertion makes a failed
     * registration roll back only its own reservation.
     */
    private final Object registrationLock = new Object();
    private final Map<Key, LongAdder> counters = new ConcurrentHashMap<>();
    private final Map<Key, TimerData> timers = new ConcurrentHashMap<>();
    private final Map<Key, Supplier<Number>> gauges = new ConcurrentHashMap<>();
    private final Map<Key, HistogramData> histograms = new ConcurrentHashMap<>();
    /** Final rendered Prometheus sample name (labels included) → owning meter. */
    private final Map<String, Owner> renderedSeries = new ConcurrentHashMap<>();
    /** Label-independent Prometheus name → owning meter: meter family names
     *  plus timer/histogram suffixed names, so family types cannot disagree. */
    private final Map<String, Owner> ownedNames = new ConcurrentHashMap<>();

    public MetricsDefault() {
        this(DEFAULT_MAX_SERIES);
    }

    /** Test/embedded form with an explicit series budget. */
    MetricsDefault(int maxSeries) {
        if (maxSeries <= 0) {
            throw new IllegalArgumentException("maxSeries must be positive: " + maxSeries);
        }
        this.maxSeries = maxSeries;
    }

    @Override
    public Counter counter(String name) {
        return counter(name, Map.of());
    }

    @Override
    public Counter counter(String name, Map<String, String> labels) {
        Key key = key(name, labels);
        LongAdder existing = counters.get(key);
        if (existing != null) {
            return new CounterImpl(existing);
        }
        String base = prometheusName(key.name());
        synchronized (registrationLock) {
            existing = counters.get(key);
            if (existing != null) {
                return new CounterImpl(existing);
            }
            boolean fresh = admitLocked(key);
            try {
                registerMeter(key, "counter", new String[]{base},
                    new String[]{base + renderLabels(key.labels())});
            } catch (RuntimeException failure) {
                if (fresh) admitted.remove(key);
                throw failure;
            }
            return new CounterImpl(counters.computeIfAbsent(key, k -> new LongAdder()));
        }
    }

    @Override
    public Timer timer(String name) {
        return timer(name, Map.of());
    }

    @Override
    public Timer timer(String name, Map<String, String> labels) {
        Key key = key(name, labels);
        if (timers.containsKey(key)) {
            return new TimerImpl(timers.get(key));
        }
        String base = prometheusName(key.name());
        String renderedLabels = renderLabels(key.labels());
        synchronized (registrationLock) {
            if (timers.containsKey(key)) {
                return new TimerImpl(timers.get(key));
            }
            boolean fresh = admitLocked(key);
            try {
                registerMeter(key, "timer",
                    new String[]{base + "_count", base + "_seconds_total"},
                    new String[]{base + "_count" + renderedLabels, base + "_seconds_total" + renderedLabels});
            } catch (RuntimeException failure) {
                if (fresh) admitted.remove(key);
                throw failure;
            }
            return new TimerImpl(timers.computeIfAbsent(key, k -> new TimerData()));
        }
    }

    @Override
    public void gauge(String name, Supplier<Number> supplier) {
        gauge(name, Map.of(), supplier);
    }

    @Override
    public void gauge(String name, Map<String, String> labels, Supplier<Number> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        Key key = key(name, labels);
        String base = prometheusName(key.name());
        synchronized (registrationLock) {
            boolean fresh = admitLocked(key);
            try {
                registerMeter(key, "gauge", new String[]{base},
                    new String[]{base + renderLabels(key.labels())});
            } catch (RuntimeException failure) {
                if (fresh) admitted.remove(key);
                throw failure;
            }
            gauges.put(key, supplier);
        }
    }

    @Override
    public Histogram histogram(String name) {
        return histogram(name, Map.of());
    }

    @Override
    public Histogram histogram(String name, Map<String, String> labels) {
        Key key = key(name, labels);
        if (histograms.containsKey(key)) {
            return new HistogramImpl(histograms.get(key));
        }
        String base = prometheusName(key.name());
        String renderedLabels = renderLabels(key.labels());
        List<String> renderedNames = new ArrayList<>();
        for (long bound : Metrics.DEFAULT_LATENCY_BUCKETS_NANOS) {
            renderedNames.add(base + "_bucket"
                + renderLabels(withLabel(key.labels(), "le", seconds(bound))));
        }
        renderedNames.add(base + "_count" + renderedLabels);
        renderedNames.add(base + "_sum" + renderedLabels);
        synchronized (registrationLock) {
            if (histograms.containsKey(key)) {
                return new HistogramImpl(histograms.get(key));
            }
            boolean fresh = admitLocked(key);
            try {
                registerMeter(key, "histogram",
                    new String[]{base, base + "_bucket", base + "_count", base + "_sum"},
                    renderedNames.toArray(String[]::new));
            } catch (RuntimeException failure) {
                if (fresh) admitted.remove(key);
                throw failure;
            }
            return new HistogramImpl(histograms.computeIfAbsent(key, k -> new HistogramData()));
        }
    }

    /**
     * Fails fast when a registration would occupy a Prometheus family or
     * rendered sample name another meter owns. Family names are
     * label-independent: {@code counter("x")} and {@code histogram("x")} both
     * declare a family {@code x}, and timers occupy
     * {@code _count}/{@code _seconds_total}, so those collide even when their
     * labels differ. Rendered sample names catch two raw label maps that
     * sanitize to the same Prometheus labels. Re-registering the exact same
     * kind+name+labels is fine (a gauge refresh or a new label set of the
     * same metric).
     */
    private void registerMeter(Key key, String kind, String[] owned, String[] rendered) {
        Owner familyOwner = new Owner(kind, key.name(), Map.of());
        Owner seriesOwner = new Owner(kind, key.name(), key.labels());
        List<String> claimed = claimNames(ownedNames, familyOwner, owned);
        try {
            claimNames(renderedSeries, seriesOwner, rendered);
        } catch (RuntimeException failure) {
            // A failed registration must not leave its family claims behind.
            for (String name : claimed) {
                ownedNames.remove(name, familyOwner);
            }
            throw failure;
        }
    }

    private static List<String> claimNames(Map<String, Owner> names, Owner owner, String... claims) {
        List<String> inserted = new ArrayList<>();
        for (String rendered : claims) {
            Owner previous = names.putIfAbsent(rendered, owner);
            if (previous == null) {
                inserted.add(rendered);
            } else if (!previous.equals(owner)) {
                // A multi-name registration must not leave its earlier claims
                // behind when a later one collides.
                for (String added : inserted) {
                    names.remove(added, owner);
                }
                throw new IllegalArgumentException(
                    "Metric series '" + owner + "' renders as the same "
                        + "Prometheus series '" + rendered + "' as the earlier registration '"
                        + previous
                        + "' — rename one of them");
            }
        }
        return inserted;
    }

    // ── Single-value accessors (test/verification surface, not SPI) ──────
    // The /metrics route renders whole registries through prometheusText();
    // these read one meter by name (and optional labels) for assertions, so
    // they stay on the concrete class — neither the Metrics SPI nor the
    // MetricsSnapshot view exposes them.

    public long counterValue(String name) {
        return counterValue(name, Map.of());
    }

    public long counterValue(String name, Map<String, String> labels) {
        LongAdder adder = counters.get(key(name, labels));
        return adder == null ? 0L : adder.sum();
    }

    public long timerCount(String name) {
        return timerCount(name, Map.of());
    }

    public long timerCount(String name, Map<String, String> labels) {
        TimerData data = timers.get(key(name, labels));
        return data == null ? 0 : data.count.sum();
    }

    public double timerTotalSeconds(String name) {
        return timerTotalSeconds(name, Map.of());
    }

    public double timerTotalSeconds(String name, Map<String, String> labels) {
        TimerData data = timers.get(key(name, labels));
        return data == null ? 0.0 : data.totalNanos.sum() / 1_000_000_000.0;
    }

    public double gaugeValue(String name) {
        return gaugeValue(name, Map.of());
    }

    public double gaugeValue(String name, Map<String, String> labels) {
        Supplier<Number> supplier = gauges.get(key(name, labels));
        Number value = supplier == null ? null : supplier.get();
        return value == null ? 0.0 : value.doubleValue();
    }

    public long histogramCount(String name) {
        return histogramCount(name, Map.of());
    }

    public long histogramCount(String name, Map<String, String> labels) {
        HistogramData data = histograms.get(key(name, labels));
        return data == null ? 0 : data.count();
    }

    public double histogramTotalSeconds(String name) {
        return histogramTotalSeconds(name, Map.of());
    }

    public double histogramTotalSeconds(String name, Map<String, String> labels) {
        HistogramData data = histograms.get(key(name, labels));
        return data == null ? 0.0 : data.totalNanos() / 1_000_000_000.0;
    }

    /** Renders the registry as Prometheus text format ({@code /metrics} route). */
    public String prometheusText() {
        StringBuilder sb = new StringBuilder();

        // One TYPE line per rendered series name, even when several label sets
        // share it; a scrape rejects a metric whose type flips between series.
        Map<String, String> types = new TreeMap<>();
        counters.keySet().forEach(key ->
            types.put(prometheusName(key.name()), "counter"));
        timers.keySet().forEach(key -> {
            String base = prometheusName(key.name());
            types.put(base + "_count", "counter");
            types.put(base + "_seconds_total", "counter");
        });
        gauges.keySet().forEach(key ->
            types.put(prometheusName(key.name()), "gauge"));
        histograms.keySet().forEach(key ->
            types.put(prometheusName(key.name()), "histogram"));
        types.forEach((name, type) ->
            sb.append("# TYPE ").append(name).append(' ').append(type).append('\n'));

        counters.entrySet().stream()
            .sorted(byKey())
            .forEach(entry -> sb.append(renderCounter(entry.getKey(), entry.getValue())));
        timers.entrySet().stream()
            .sorted(byKey())
            .forEach(entry -> sb.append(renderTimer(entry.getKey(), entry.getValue())));
        gauges.entrySet().stream()
            .sorted(byKey())
            .forEach(entry -> sb.append(renderGauge(entry.getKey(), entry.getValue())));
        histograms.entrySet().stream()
            .sorted(byKey())
            .forEach(entry -> sb.append(renderHistogram(entry.getKey(), entry.getValue())));
        return sb.toString();
    }

    private static Comparator<Map.Entry<Key, ?>> byKey() {
        return Comparator
            .comparing((Map.Entry<Key, ?> entry) -> entry.getKey().name())
            .thenComparing(entry -> renderLabels(entry.getKey().labels()));
    }

    private static String renderCounter(Key key, LongAdder adder) {
        return prometheusName(key.name()) + renderLabels(key.labels())
            + " " + adder.sum() + "\n";
    }

    private static String renderTimer(Key key, TimerData data) {
        String name = prometheusName(key.name());
        String labels = renderLabels(key.labels());
        return name + "_count" + labels + " " + data.count() + "\n"
            + name + "_seconds_total" + labels + " "
            + Double.toString(data.totalNanos() / 1_000_000_000.0) + "\n";
    }

    private static String renderGauge(Key key, Supplier<Number> supplier) {
        double value;
        try {
            Number number = supplier.get();
            value = number == null ? Double.NaN : number.doubleValue();
        } catch (RuntimeException ex) {
            value = Double.NaN; // a broken gauge must not 500 the /metrics route
        }
        return prometheusName(key.name()) + renderLabels(key.labels())
            + " " + value + "\n";
    }

    private static String renderHistogram(Key key, HistogramData data) {
        String base = prometheusName(key.name());
        StringBuilder sb = new StringBuilder();
        long cumulative = 0;
        for (int i = 0; i < data.bucketCount(); i++) {
            cumulative += data.bucketCount(i);
            long bound = data.bucketBoundNanos(i);
            sb.append(base).append("_bucket")
                .append(renderLabels(withLabel(key.labels(), "le", seconds(bound))))
                .append(' ').append(cumulative).append('\n');
        }
        sb.append(base).append("_bucket")
            .append(renderLabels(withLabel(key.labels(), "le", "+Inf")))
            .append(' ').append(data.count()).append('\n');
        sb.append(base).append("_count").append(renderLabels(key.labels()))
            .append(' ').append(data.count()).append('\n');
        sb.append(base).append("_sum").append(renderLabels(key.labels()))
            .append(' ').append(Double.toString(data.totalNanos() / 1_000_000_000.0))
            .append('\n');
        return sb.toString();
    }

    private static Map<String, String> withLabel(
            Map<String, String> labels, String name, String value) {
        Map<String, String> copy = new LinkedHashMap<>(labels);
        copy.put(name, value);
        return Map.copyOf(copy);
    }

    private static String seconds(long nanos) {
        return Double.toString(nanos / 1_000_000_000.0);
    }

    /** Sanitizes a metric name to Prometheus name rules
     *  ([a-zA-Z0-9_:]), preventing format-breaking characters (spaces,
     *  newlines) from reaching the text exposition. */
    private static String prometheusName(String name) {
        String sanitized = name.replaceAll("[^a-zA-Z0-9_:]", "_");
        if (sanitized.isEmpty()) {
            return "_";
        }
        char first = sanitized.charAt(0);
        // The exposition grammar requires [a-zA-Z_:] first; a scrape rejects
        // the whole payload over one such name.
        return first >= '0' && first <= '9' ? "_" + sanitized : sanitized;
    }

    /** Renders a sorted label set, escaped for the Prometheus text format. */
    private static String renderLabels(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("{");
        labels.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> {
                if (sb.length() > 1) {
                    sb.append(',');
                }
                sb.append(prometheusLabelName(entry.getKey())).append("=\"")
                    .append(escapeLabelValue(entry.getValue())).append('"');
            });
        return sb.append('}').toString();
    }

    private static String prometheusLabelName(String name) {
        String sanitized = name.replaceAll("[^a-zA-Z0-9_]", "_");
        if (sanitized.isEmpty()) {
            return "_";
        }
        char first = sanitized.charAt(0);
        return first >= '0' && first <= '9' ? "_" + sanitized : sanitized;
    }

    private static String escapeLabelValue(String value) {
        return value.replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace("\"", "\\\"");
    }

    /** Returns true only when this call reserved a new budget slot; caller holds registrationLock. */
    private boolean admitLocked(Key key) {
        if (admitted.contains(key)) {
            return false;
        }
        if (admitted.size() >= maxSeries) {
            throw new IllegalArgumentException(
                "Metric series budget exceeded (" + maxSeries
                    + " name+label sets): metric '" + key.name()
                    + "' must use bounded label values; aggregate or drop the "
                    + "dimension before recording");
        }
        admitted.add(key);
        return true;
    }

    private static Key key(String name, Map<String, String> labels) {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("metric name must not be blank");
        }
        if (labels == null || labels.isEmpty()) {
            return new Key(name, Map.of());
        }
        if (labels.size() > MAX_LABELS) {
            throw new IllegalArgumentException(
                "metric " + name + " has " + labels.size() + " labels; at most " + MAX_LABELS
                    + " bounded dimensions are supported");
        }
        Set<String> renderedLabelNames = new HashSet<>();
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            String labelName = entry.getKey();
            String labelValue = entry.getValue();
            Objects.requireNonNull(labelName, "label name");
            Objects.requireNonNull(labelValue, "label value");
            if (labelName.isBlank()) {
                throw new IllegalArgumentException("metric label name must not be blank");
            }
            if (labelValue.isEmpty()) {
                throw new IllegalArgumentException(
                    "metric label '" + labelName + "' must not have an empty value");
            }
            String rendered = prometheusLabelName(labelName);
            if (!renderedLabelNames.add(rendered)) {
                throw new IllegalArgumentException(
                    "metric '" + name + "' has label names that render identically in"
                        + " Prometheus ('" + labelName + "' -> '" + rendered + "');"
                        + " rename one of them");
            }
        }
        return new Key(name, labels);
    }

    /** Meter identity used for collision ownership. Family claims pass no labels. */
    private record Owner(String kind, String name, Map<String, String> labels) {}

    private record Key(String name, Map<String, String> labels) {
        Key {
            labels = Map.copyOf(labels);
        }
    }

    private static final class CounterImpl implements Counter {
        private final LongAdder adder;

        CounterImpl(LongAdder adder) {
            this.adder = adder;
        }

        @Override
        public void increment() {
            adder.increment();
        }

        @Override
        public void add(long delta) {
            adder.add(delta);
        }

        @Override
        public long value() {
            return adder.sum();
        }
    }

    private static final class TimerImpl implements Timer {
        private final TimerData data;

        TimerImpl(TimerData data) {
            this.data = data;
        }

        @Override
        public void record(long nanos) {
            data.count.increment();
            data.totalNanos.add(nanos);
        }

        @Override
        public long count() {
            return data.count();
        }

        @Override
        public long totalNanos() {
            return data.totalNanos();
        }
    }

    private static final class TimerData {
        private final LongAdder count = new LongAdder();
        private final LongAdder totalNanos = new LongAdder();

        public long count() {
            return count.sum();
        }

        public long totalNanos() {
            return totalNanos.sum();
        }
    }

    private static final class HistogramImpl implements Histogram {
        private final HistogramData data;

        HistogramImpl(HistogramData data) {
            this.data = data;
        }

        @Override
        public void record(long nanos) {
            data.record(nanos);
        }

        @Override
        public long count() {
            return data.count();
        }

        @Override
        public long totalNanos() {
            return data.totalNanos();
        }
    }

    private static final class HistogramData {
        private final long[] bounds = Metrics.DEFAULT_LATENCY_BUCKETS_NANOS.stream()
            .mapToLong(Long::longValue).toArray();
        private final LongAdder[] buckets = new LongAdder[bounds.length];
        private final LongAdder count = new LongAdder();
        private final LongAdder totalNanos = new LongAdder();

        HistogramData() {
            for (int i = 0; i < buckets.length; i++) {
                buckets[i] = new LongAdder();
            }
        }

        void record(long nanos) {
            count.increment();
            totalNanos.add(nanos);
            for (int i = 0; i < bounds.length; i++) {
                if (nanos <= bounds[i]) {
                    buckets[i].increment(); // non-cumulative; renderer prefixes
                    return;
                }
            }
        }

        int bucketCount() {
            return bounds.length;
        }

        long bucketBoundNanos(int index) {
            return bounds[index];
        }

        long bucketCount(int index) {
            return buckets[index].sum();
        }

        long count() {
            return count.sum();
        }

        long totalNanos() {
            return totalNanos.sum();
        }
    }
}
