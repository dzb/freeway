package com.jujin.freeway.ioc.event;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runtime subscriptions are added and removed on the bus's public API from
 * application threads. A subscribe that is blocked in the list must not be
 * able to land in a list a concurrent unsubscribe/clear has already detached
 * from the registry.
 */
class EventSubscriptionIndexConcurrencyTest {

    /** Calls the subclass add while a test can hold it inside the index mutation. */
    static final class BlockingSubscriptionList extends CopyOnWriteArrayList<Subscription<?>> {
        final CountDownLatch addEntered = new CountDownLatch(1);
        final CountDownLatch releaseAdd = new CountDownLatch(1);

        void seed(Subscription<?> subscription) {
            super.add(subscription);
        }

        @Override
        public boolean add(Subscription<?> subscription) {
            addEntered.countDown();
            try {
                if (!releaseAdd.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("subscription add was not released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return super.add(subscription);
        }
    }

    @Test
    void concurrentClassUnsubscribeDoesNotLoseANewSubscription() throws Exception {
        EventSubscriptionIndex index = new EventSubscriptionIndex(List.of());
        BlockingSubscriptionList list = new BlockingSubscriptionList();
        Subscription<String> keeper = new Subscription<>(String.class, s -> {}, null);
        list.seed(keeper);
        Map<Class<?>, List<Subscription<?>>> runtimeSubs = runtimeClassMap(index);
        runtimeSubs.put(String.class, list);

        Thread subscriber = new Thread(() -> index.subscribeClass(String.class, s -> {}));
        subscriber.start();
        assertTrue(list.addEntered.await(2, TimeUnit.SECONDS));

        Thread unsubscriber = new Thread(() -> index.unsubscribe(keeper));
        unsubscriber.start();
        // Give the old unsynchronized remove a window to detach the empty list
        // while the subscribe is parked before its add.
        Thread.sleep(50);
        list.releaseAdd.countDown();
        subscriber.join(2_000);
        unsubscriber.join(2_000);

        List<Subscription<?>> remaining = runtimeClassMap(index).get(String.class);
        assertNotNull(remaining,
            "the map entry was detached while a new subscription was being added");
        assertEquals(1, remaining.size(),
            "the new subscription must survive the concurrent unsubscribe");
    }

    @Test
    void concurrentTopicUnsubscribeDoesNotLoseANewSubscription() throws Exception {
        EventSubscriptionIndex index = new EventSubscriptionIndex(List.of());
        BlockingSubscriptionList list = new BlockingSubscriptionList();
        Subscription<Object> keeper = new Subscription<>(Object.class, p -> {}, "topic");
        list.seed(keeper);
        Map<String, List<Subscription<?>>> topicSubs = runtimeTopicMap(index);
        topicSubs.put("topic", list);

        Thread subscriber = new Thread(() -> index.subscribeTopic("topic", p -> {}));
        subscriber.start();
        assertTrue(list.addEntered.await(2, TimeUnit.SECONDS));

        Thread unsubscriber = new Thread(() -> index.unsubscribe(keeper));
        unsubscriber.start();
        Thread.sleep(50);
        list.releaseAdd.countDown();
        subscriber.join(2_000);
        unsubscriber.join(2_000);

        List<Subscription<?>> remaining = runtimeTopicMap(index).get("topic");
        assertNotNull(remaining,
            "the topic map entry was detached while a new subscription was being added");
        assertEquals(1, remaining.size(),
            "the new topic subscription must survive the concurrent unsubscribe");
    }

    @Test
    void subscribeAfterCloseIsRejected() {
        EventSubscriptionIndex index = new EventSubscriptionIndex(List.of());
        index.clearRuntime();

        assertThrows(IllegalStateException.class,
            () -> index.subscribeClass(String.class, s -> {}));
        assertThrows(IllegalStateException.class,
            () -> index.subscribeTopic("topic", p -> {}));
    }

    @SuppressWarnings("unchecked")
    private static Map<Class<?>, List<Subscription<?>>> runtimeClassMap(
        EventSubscriptionIndex index
    ) throws Exception {
        Field field = EventSubscriptionIndex.class.getDeclaredField("runtimeSubs");
        field.setAccessible(true);
        return (Map<Class<?>, List<Subscription<?>>>) field.get(index);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<Subscription<?>>> runtimeTopicMap(
        EventSubscriptionIndex index
    ) throws Exception {
        Field field = EventSubscriptionIndex.class.getDeclaredField("runtimeTopicSubs");
        field.setAccessible(true);
        return (Map<String, List<Subscription<?>>>) field.get(index);
    }
}
