package com.jujin.freeway.flow.internal;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.commons.util.ContextExecutor;
import com.jujin.freeway.commons.util.LazyValue;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.FlowBranching;
import com.jujin.freeway.flow.FlowEventBus;
import com.jujin.freeway.flow.FlowException;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Flow context: the data map, the run's event bus and the stop signal.
 *
 * <p>Branch isolation is a {@link ScopedValue} frame, not a thread-local
 * stack: {@link #beginBranch()} creates an immutable child of the current
 * frame, and {@link FlowBranching.Branch#run} binds it for the branch body.
 * Nested PARALLEL branches inherit the enclosing frame through
 * {@link #capturing(Executor)}, so an inner branch writes into its outer
 * branch's buffer instead of escaping to the root — the frame is carried by
 * the work, never by the worker's thread.</p>
 *
 * <p>While a branch runs, every write lands in its buffer and every read sees
 * buffer-then-parent, so branches cannot race on the same key. Committing the
 * returned scope folds the buffer into the parent and fails on a genuine
 * write-write conflict (this branch wrote a key whose parent value moved since
 * its first write); closing it without a commit discards the buffer,
 * including when the branch threw. {@code join: "shared"} skips the buffer —
 * writes land in the fork's enclosing frame (or the root at top level).</p>
 *
 * <p>A null value means "cleared": it reads back as null and disappears from
 * {@code containsKey} (the backing map forbids null values, so a sentinel
 * stores the clearing inside a layer).</p>
 *
 * <p>A write that carries no frame while a branch scope is open is refused.
 * The frame follows the work, not the thread, so a task that starts a thread
 * or pool of its own loses it: that thread's write would land in the root map
 * with no buffer, no conflict detection and no merge, and the isolation the
 * fork declared would disappear without an error. Silence was the one failure
 * mode this class could still produce, and it was the only one left unguarded
 * — every other misuse (running after the scope ended, folding out of LIFO
 * order, a write-write conflict) already fails loudly.</p>
 */
public final class FlowContextImpl implements FlowContext, FlowBranching {
    /** Sentinel for "cleared in this layer" (the CHM root simply drops the key). */
    private static final Object REMOVED = new Object();

    /** Sentinel for "the parent held no value" — a layer map forbids null. */
    private static final Object NO_BASE = new Object();

    /** One branch-local write layer: what changed, and the parent value each change started from. */
    private static final class Layer {
        final Map<String, Object> writes = new ConcurrentHashMap<>();
        final Map<String, Object> bases = new ConcurrentHashMap<>();
        /** Effective parent data captured at branch start (fork-time snapshot). */
        final Map<String, Object> snapshot;
        /** Set when the branch owning this layer committed or closed. */
        volatile boolean settled;
        /** Child frames not yet committed/closed; a parent cannot fold first. */
        final java.util.concurrent.atomic.AtomicInteger openChildren =
            new java.util.concurrent.atomic.AtomicInteger();

        Layer(Map<String, Object> snapshot) {
            this.snapshot = Map.copyOf(snapshot);
        }
    }

    /** One branch's position: its own layer plus the enclosing frame (null = root). */
    private record BranchFrame(Layer layer, BranchFrame parent) {}

    /** Active contexts on this execution path, including an enclosing run on another context. */
    private record Binding(FlowContextImpl owner, BranchFrame frame, Binding outer) {}

    private static final ScopedValue<Binding> FRAME = ScopedValue.newInstance();

    private static Binding binding() {
        return FRAME.isBound() ? FRAME.get() : null;
    }

    private final Map<String, Object> root = new ConcurrentHashMap<>();
    private final Object mergeLock = new Object();
    /** Open branch layers; a frame-less write is only legal while this is 0. */
    private final java.util.concurrent.atomic.AtomicInteger openLayers =
        new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Wraps an executor so each task runs with the submitting thread's branch
     * frame. This is how a PARALLEL fork carries its scope to the worker:
     * {@link #beginBranch()} inside the task then chains onto the inherited
     * frame instead of starting at the root, and nested forks compose.
     */
    public static Executor capturing(Executor delegate) {
        return ContextExecutor.wrap(delegate, FRAME);
    }
    private final LazyValue<FlowEventBus> eventBus = LazyValue.of(FlowEventBus::new);
    private volatile boolean stopped;

    public FlowContextImpl() {
        this(null);
    }

    public FlowContextImpl(String instanceId) {
        root.put("instanceId", instanceId == null ? "" : instanceId);
        root.put("context", this);
    }

    // --- flow control ---

    @Override
    public void stop() {
        stopped = true;
    }

    @Override
    public boolean isStopped() {
        return stopped;
    }

    // --- event bus ---

    @Override
    public FlowEventBus eventBus() {
        return eventBus.get();
    }

    // --- data ---

    @Override
    public Map<String, Object> data() {
        return new DataView();
    }

    @Override
    public FlowBranching.Branch beginBranch() {
        BranchFrame parent = currentFrame();
        Map<String, Object> snapshot = effectiveAt(parent);
        if (parent != null) {
            parent.layer().openChildren.incrementAndGet();
        }
        openLayers.incrementAndGet();
        return new LayerScope(new BranchFrame(new Layer(snapshot), parent));
    }

    /** Effective parent data for a frame at this instant. */
    private Map<String, Object> effectiveAt(BranchFrame frame) {
        if (frame == null) {
            Map<String, Object> out = new LinkedHashMap<>(root);
            out.values().removeIf(Objects::isNull);
            return out;
        }
        Map<String, Object> out = new LinkedHashMap<>(frame.layer().snapshot);
        frame.layer().writes.forEach((k, v) -> {
            if (v == REMOVED) out.remove(k);
            else out.put(k, v);
        });
        return out;
    }

    private static Object maskBase(Object base) {
        return base == null ? NO_BASE : base;
    }

    private static Object unmaskBase(Object masked) {
        return masked == NO_BASE ? null : masked;
    }

    /**
     * One branch's handle to its layer. Commit folds it; close discards it
     * unless it was committed — so the caller chooses between the two by
     * structure (try-with-resources), not by remembering a cleanup call. The
     * discard removes the layer by identity, which keeps the parent stack
     * intact however deeply a failure unwound nested branches.
     */
    private final class LayerScope implements Branch {
        private final BranchFrame frame;
        private boolean settled;

        private LayerScope(BranchFrame frame) {
            this.frame = frame;
        }

        @Override
        public void run(Runnable body) {
            if (settled) {
                throw new IllegalStateException(
                    "Branch scope already closed — running after the scope "
                        + "ended would write into a folded layer");
            }
            ScopedValue.where(FRAME, new Binding(FlowContextImpl.this, frame, binding())).run(body);
        }

        @Override
        public void commit() {
            if (settled) {
                throw new IllegalStateException(
                    "Branch scope already closed — a commit after the scope "
                        + "ended would fold a layer that is no longer open");
            }
            if (frame.layer().openChildren.get() > 0) {
                throw new IllegalStateException(
                    "Branch layers must merge in LIFO order — a nested "
                        + "branch outlived its enclosing walk");
            }
            mergeLayer(frame);
            settled = true;
            releaseParent();
            openLayers.decrementAndGet();
        }

        @Override
        public void close() {
            if (settled) {
                return;
            }
            if (frame.layer().openChildren.get() > 0) {
                throw new IllegalStateException(
                    "Branch layers must close in LIFO order — a nested "
                        + "branch outlived its enclosing walk");
            }
            settled = true;
            frame.layer().settled = true; // a discarded parent rejects late children
            releaseParent();
            openLayers.decrementAndGet();
        }

        private void releaseParent() {
            BranchFrame parent = frame.parent();
            if (parent != null) {
                parent.layer().openChildren.decrementAndGet();
            }
        }
    }

    /** Effective value: innermost layer that touched the key wins, then the root. */
    private Object readThrough(String key) {
        return valueAt(currentFrame(), key);
    }

    private void writeThrough(String key, Object value) {
        BranchFrame frame = currentFrame();
        Object stored = value == null ? REMOVED : value;
        if (frame == null) {
            int open = openLayers.get();
            if (open > 0) {
                // The thread lost the frame it should have carried. Writing the
                // root map here would undo the branch's isolation silently, so
                // the refusal replaces the write it cannot honour.
                throw new IllegalStateException(
                    "Branch write isolation was lost: this thread carries no branch frame while "
                        + open + " branch scope(s) are open in this context, so the write to '"
                        + key + "' would land in the root map — no buffer, no conflict check, no"
                        + " merge, and no error. A task that starts its own thread or pool loses"
                        + " the frame exactly this way; so does handing the context to a callback"
                        + " that runs on another thread. Do the write inside the branch body, and"
                        + " use a PARALLEL node to overlap work instead of a thread inside a task:"
                        + " the engine's forks carry the frame to their workers, a thread you start"
                        + " does not.");
            }
            if (value == null) root.remove(key);
            else root.put(key, value);
            return;
        }
        requireOpen(frame, key);
        Layer top = frame.layer();
        if (!top.bases.containsKey(key)) {
            // A recorded null baseline is a baseline: containsKey keeps a later
            // sibling write from refreshing it and hiding a conflict. The base
            // is the fork-time snapshot value, not the parent's live value —
            // otherwise a sibling committing first would make the second write
            // look conflict-free (last-writer-wins).
            Object base = top.snapshot.get(key);
            top.bases.put(key, maskBase(base));
        }
        top.writes.put(key, stored);
    }

    /** A settled layer (committed or discarded) must not receive late writes. */
    private static void requireOpen(BranchFrame frame, String key) {
        for (BranchFrame current = frame; current != null; current = current.parent()) {
            if (current.layer().settled) {
                throw new IllegalStateException(
                    "Branch scope already ended: writing '" + key
                        + "' would land in a layer that has already committed or closed"
                        + " and would never be seen — captured or wrapped work must finish"
                        + " before the branch commits or closes");
            }
        }
    }

    private BranchFrame currentFrame() {
        for (Binding binding = binding(); binding != null; binding = binding.outer()) {
            if (binding.owner() == this) return binding.frame();
        }
        return null;
    }
    private Object valueAt(BranchFrame frame, String key) {
        for (BranchFrame current = frame; current != null; current = current.parent()) {
            Layer layer = current.layer();
            if (layer.writes.containsKey(key)) {
                Object v = layer.writes.get(key);
                return v == REMOVED ? null : v;
            }
            if (layer.snapshot != null) {
                // The snapshot is the complete inherited view captured when
                // this branch began; walking further would observe sibling
                // commits that happened after the fork.
                return layer.snapshot.get(key);
            }
        }
        return root.get(key);
    }

    private void mergeLayer(BranchFrame frame) {
        Layer layer = frame.layer();
        BranchFrame parent = frame.parent();
        Layer target = parent == null ? null : parent.layer();
        synchronized (mergeLock) {
            if (target != null && target.settled) {
                throw new IllegalStateException(
                    "Branch layers must merge in LIFO order — a nested "
                        + "branch outlived its enclosing walk");
            }
            // Validate the whole layer before mutating: a conflict on the
            // second key must not leave the first one merged into the parent.
            for (Map.Entry<String, Object> change : layer.writes.entrySet()) {
                String key = change.getKey();
                Object base = unmaskBase(layer.bases.get(key));
                Object current = valueAt(parent, key);
                if (!Objects.equals(current, base)) {
                    throw new FlowException(
                        "PARALLEL branches wrote conflicting values for key '"
                            + key + "': parent holds " + current
                            + " while this branch based its write on " + base
                            + " — let one branch own the key, or declare"
                            + " join: \"shared\" on the fork to opt out of"
                            + " conflict detection");
                }
            }
            for (Map.Entry<String, Object> change : layer.writes.entrySet()) {
                String key = change.getKey();
                if (target == null) {
                    if (change.getValue() == REMOVED) root.remove(key);
                    else root.put(key, change.getValue());
                } else {
                    target.bases.putIfAbsent(key, layer.bases.get(key));
                    target.writes.put(key, change.getValue());
                }
            }
            layer.settled = true;
        }
    }

    // --- serialization (diagnostic) ---

    /** Rebuilds a context from a {@link #toJson()} document (data only). */
    public static FlowContextImpl fromJson(String json) {
        FlowContextImpl ctx = new FlowContextImpl();
        if (json != null && !json.isEmpty()) {
            JsonObject o = JsonUtils.parseObject(json);
            Boolean wasStopped = o.getBoolean("stopped");
            ctx.stopped = wasStopped != null && wasStopped;
            JsonObject dataObj = o.getObject("data");
            if (dataObj != null) {
                ctx.root.putAll(dataObj.toMap());
            }
        }
        return ctx;
    }

    @Override
    public String toJson() {
        JsonObject dataObj = JsonUtils.object();
        for (Map.Entry<String, Object> entry : effectiveSnapshot().entrySet()) {
            if (!"context".equals(entry.getKey())) {
                dataObj.put(entry.getKey(), entry.getValue());
            }
        }
        JsonObject o = JsonUtils.object();
        o.put("stopped", stopped);
        o.put("data", dataObj);
        return JsonUtils.toJson(o);
    }

    private Map<String, Object> effectiveSnapshot() {
        BranchFrame frame = currentFrame();
        if (frame == null) {
            Map<String, Object> out = new LinkedHashMap<>(root);
            out.values().removeIf(Objects::isNull);
            return out;
        }
        Map<String, Object> out = new LinkedHashMap<>(frame.layer().snapshot);
        frame.layer().writes.forEach((k, v) -> {
            if (v == REMOVED) out.remove(k);
            else out.put(k, v);
        });
        return out;
    }

    /**
     * Live view of the effective data: reads walk the branch layers, writes
     * land in the current layer (or the root outside any branch).
     */
    private final class DataView extends AbstractMap<String, Object> {
        @Override
        public Object get(Object key) {
            return key instanceof String k ? readThrough(k) : null;
        }

        @Override
        public boolean containsKey(Object key) {
            return key instanceof String k && readThrough(k) != null;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public int size() {
                    return effectiveSnapshot().size();
                }

                @Override
                public Iterator<Entry<String, Object>> iterator() {
                    Iterator<String> keys = effectiveSnapshot().keySet().iterator();
                    return new Iterator<>() {
                        private String current;

                        @Override
                        public boolean hasNext() {
                            return keys.hasNext();
                        }

                        @Override
                        public Entry<String, Object> next() {
                            current = keys.next();
                            return new SimpleEntry<>(current, readThrough(current)) {
                                @Override
                                public Object setValue(Object value) {
                                    Object previous = DataView.this.put(getKey(), value);
                                    super.setValue(value);
                                    return previous;
                                }
                            };
                        }

                        @Override
                        public void remove() {
                            if (current == null) throw new IllegalStateException();
                            DataView.this.remove(current);
                            current = null;
                        }
                    };
                }
            };
        }

        @Override
        public Object put(String key, Object value) {
            Object previous = readThrough(key);
            writeThrough(key, value);
            return previous;
        }

        @Override
        public Object remove(Object key) {
            if (!(key instanceof String k)) return null;
            Object previous = readThrough(k);
            writeThrough(k, null);
            return previous;
        }

        @Override
        public void clear() {
            for (String key : effectiveSnapshot().keySet()) remove(key);
        }
    }
}
