package com.jujin.freeway.ioc.event;

import com.jujin.freeway.ioc.Container;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Internal subscription registry for {@link EventBus}. Kept in the same
 * package because {@link Subscription} exposes package-private construction
 * and dispatch methods.
 */
final class EventSubscriptionIndex {

    private final List<EventSubscriber<?>> moduleSubscribers;
    private final Map<Class<?>, List<Subscription<?>>> runtimeSubs =
        new ConcurrentHashMap<>();
    private final Map<String, List<Subscription<?>>> runtimeTopicSubs =
        new ConcurrentHashMap<>();
    private volatile ModuleIndex moduleIndex;
    /** Serializes runtime mutations and close, so an add cannot be lost to a concurrent remove/clear. */
    private final Object mutationLock = new Object();
    /** Subscription sequence within this index; guarded by mutationLock. */
    private long runtimeSequence;
    /** Set by {@link #clearRuntime()}; guarded by mutationLock. */
    private boolean closed;

    EventSubscriptionIndex(List<EventSubscriber<?>> moduleSubscribers) {
        this.moduleSubscribers = moduleSubscribers;
    }

    /**
     * Both class-handler groups for one dispatch, resolved in a single walk
     * of the supertype hierarchy — the hot path used by
     * {@code EventDispatcher.dispatchEvent}.
     *
     * <p>Lists returned here are safe to iterate without copying: module
     * lists are built once at composition and never mutated, runtime lists
     * are {@link CopyOnWriteArrayList}. A caller must not mutate them.</p>
     */
    ClassSubs classSubs(Class<?> eventType) {
        ensureIndexed();
        ModuleIndex idx = moduleIndex;
        Map<Class<?>, List<ModuleHandler>> moduleIdx =
            idx != null ? idx.classIdx() : Map.of();
        List<ModuleHandler> moduleDirect = moduleIdx.get(eventType);
        List<Subscription<?>> runtimeDirect = runtimeSubs.get(eventType);
        List<ModuleHandler> moduleMore = null;
        List<Subscription<?>> runtimeMore = null;
        for (Class<?> sup : SUPER_TYPES.get(eventType)) {
            List<ModuleHandler> m = moduleIdx.get(sup);
            if (m != null) {
                moduleMore = moduleMore != null ? concat(moduleMore, m) : m;
            }
            List<Subscription<?>> r = runtimeSubs.get(sup);
            if (r != null) {
                runtimeMore = runtimeMore != null ? concat(runtimeMore, r) : r;
            }
        }
        return new ClassSubs(
            merge(moduleDirect, moduleMore,
                Comparator.comparingInt(ModuleHandler::order)),
            merge(runtimeDirect, runtimeMore,
                Comparator.comparingLong((Subscription<?> sub) -> sub.sequence()))
        );
    }

    List<Consumer<Object>> topicHandlers(String topic) {
        ensureIndexed();
        ModuleIndex idx = moduleIndex;
        List<Consumer<Object>> subs = idx != null ? idx.topicIdx().get(topic) : null;
        return subs != null ? subs : List.of();
    }

    List<Subscription<?>> runtimeTopicSubs(String topic) {
        return runtimeTopicSubs.getOrDefault(topic, List.of());
    }

    /**
     * Merges direct and supertype matches, restoring the single sequence that
     * contributions (or runtime subscriptions) were registered in. Specificity
     * remains a matching rule, not an ordering rule: an ordered parent
     * subscriber must still precede a child subscriber contributed after it.
     */
    private static <T> List<T> merge(
        List<T> direct, List<T> supertypeHits, Comparator<? super T> order
    ) {
        if (supertypeHits == null) {
            return direct != null ? direct : List.of();
        }
        List<T> all = new ArrayList<>(
            supertypeHits.size() + (direct != null ? direct.size() : 0)
        );
        if (direct != null) {
            all.addAll(direct);
        }
        all.addAll(supertypeHits);
        all.sort(order);
        return all;
    }

    /** Grows the supertype-hit list; the first hit stays live until a
     *  second one forces a copy (each further hit copies again — the
     *  supertype count is tiny). */
    private static <T> List<T> concat(List<T> accumulated, List<T> next) {
        List<T> grown = new ArrayList<>(accumulated.size() + next.size());
        grown.addAll(accumulated);
        grown.addAll(next);
        return grown;
    }

    /** Module + runtime handlers matched for one event type. */
    record ClassSubs(
        List<? extends Consumer<Object>> module,
        List<Subscription<?>> runtime
    ) {
        boolean isEmpty() {
            return module.isEmpty() && runtime.isEmpty();
        }
    }

    <E> Subscription<E> subscribeClass(Class<E> eventType, Consumer<E> handler) {
        synchronized (mutationLock) {
            requireOpen();
            Subscription<E> sub = new Subscription<>(
                eventType, handler, null, runtimeSequence++);
            runtimeSubs.computeIfAbsent(eventType, k -> new CopyOnWriteArrayList<>()).add(sub);
            return sub;
        }
    }

    Subscription<Object> subscribeTopic(String topic, Consumer<Object> handler) {
        synchronized (mutationLock) {
            requireOpen();
            Subscription<Object> sub = new Subscription<>(
                Object.class, handler, Objects.requireNonNull(topic, "topic"),
                runtimeSequence++);
            runtimeTopicSubs.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>()).add(sub);
            return sub;
        }
    }

    void unsubscribe(Subscription<?> sub) {
        synchronized (mutationLock) {
            if (sub.topic() != null) {
                runtimeTopicSubs.computeIfPresent(sub.topic(), (key, subs) -> {
                    subs.remove(sub);
                    return subs.isEmpty() ? null : subs;
                });
            } else {
                runtimeSubs.computeIfPresent(sub.eventType(), (key, subs) -> {
                    subs.remove(sub);
                    return subs.isEmpty() ? null : subs;
                });
            }
        }
    }

    void clearRuntime() {
        synchronized (mutationLock) {
            closed = true;
            runtimeTopicSubs.clear();
            runtimeSubs.clear();
            moduleIndex = null;
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("EventBus is closed");
        }
    }

    private void ensureIndexed() {
        // Contributions are sealed at composition — the store never changes
        // again, so the index builds once (or after clearRuntime() nulls it).
        if (moduleIndex != null) {
            return;
        }
        synchronized (this) {
            if (moduleIndex != null) {
                return;
            }
            var classIdx = new HashMap<Class<?>, List<ModuleHandler>>();
            var topicIdx = new HashMap<String, List<Consumer<Object>>>();
            int order = 0;
            for (EventSubscriber<?> sub : moduleSubscribers) {
                Consumer<Object> handler = adapt(sub);
                if (sub.topic() == null) {
                    classIdx.computeIfAbsent(sub.eventType(), k -> new ArrayList<>())
                        .add(new ModuleHandler(order, handler));
                } else {
                    topicIdx.computeIfAbsent(sub.topic(), k -> new ArrayList<>()).add(handler);
                }
                order++;
            }
            moduleIndex = new ModuleIndex(classIdx, topicIdx);
        }
    }

    private static final ClassValue<List<Class<?>>> SUPER_TYPES =
        new ClassValue<>() {
            @Override
            protected List<Class<?>> computeValue(Class<?> type) {
                List<Class<?>> result = new ArrayList<>();
                Set<Class<?>> seen = new HashSet<>();
                Deque<Class<?>> queue = new ArrayDeque<>();
                queue.add(type);
                while (!queue.isEmpty()) {
                    Class<?> c = queue.poll();
                    Class<?> sup = c.isInterface() ? Object.class : c.getSuperclass();
                    if (sup != null && seen.add(sup)) {
                        result.add(sup);
                        queue.add(sup);
                    }
                    for (Class<?> iface : c.getInterfaces()) {
                        if (seen.add(iface)) {
                            result.add(iface);
                            queue.add(iface);
                        }
                    }
                }
                // Reflection lists Object, Cloneable and Serializable for an array,
                // but Java also matches an array of each component supertype.
                if (type.isArray() && !type.componentType().isPrimitive()) {
                    for (Class<?> component : get(type.componentType())) {
                        result.add(component.arrayType());
                    }
                }
                return List.copyOf(result);
            }
        };

    private static <E> Consumer<Object> adapt(EventSubscriber<E> sub) {
        return event -> sub.handler().accept(sub.eventType().cast(event));
    }

    /** A module handler plus its contribution position across all event types. */
    private record ModuleHandler(int order, Consumer<Object> handler)
        implements Consumer<Object> {

        @Override
        public void accept(Object event) {
            handler.accept(event);
        }
    }

    private record ModuleIndex(
        Map<Class<?>, List<ModuleHandler>> classIdx,
        Map<String, List<Consumer<Object>>> topicIdx
    ) {}
}
