package com.jujin.freeway.ioc;

import com.jujin.freeway.ioc.event.*;

import org.junit.jupiter.api.Test;


import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


    // ==================== event types ====================

/** EventBusDispatchTest: split from the former EventBusTest monolith (behavior-preserving move). */
class EventBusDispatchTest {
    @Test
    void moduleSubscribersReceiveEvents() {
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> binder.contribute(EventSubscriber.class)
                .add(EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> log.add("got:" + e.post().title())))
        );

        EventBus bus = EventBus.create(container);
        bus.publishEvent(new PostCreatedEvent(new Post("hello")));

        assertEquals(1, log.size());
        assertEquals("got:hello", log.get(0));
    }

    @Test
    void multipleModuleSubscribersAllReceive() {
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> {
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> log.add("first")));
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> log.add("second")));
            }
        );

        EventBus.create(container).publishEvent(new PostCreatedEvent(new Post("x")));

        assertEquals(2, log.size());
    }

    @Test
    void stoppableEventShortCircuits() {
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> {
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> {
                        log.add("stop");
                        e.stop();
                    }));
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> log.add("never")));
            }
        );

        EventBus.create(container).publishEvent(new PostCreatedEvent(new Post("x")));

        assertEquals(1, log.size());
        assertEquals("stop", log.get(0));
    }

    @Test
    void runtimeSubscribersReceiveEvents() {
        List<String> log = new ArrayList<>();
        Container container = Freeway.create();

        EventBus bus = EventBus.create(container);
        bus.subscribeEvent(PostCreatedEvent.class, e -> log.add("runtime"));
        bus.publishEvent(new PostCreatedEvent(new Post("x")));

        assertEquals(1, log.size());
        assertEquals("runtime", log.get(0));
    }

    @Test
    void runtimeAndModuleSubscribersBothReceive() {
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> binder.contribute(EventSubscriber.class).add(
                EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> log.add("module")))
        );

        EventBus bus = EventBus.create(container);
        bus.subscribeEvent(PostCreatedEvent.class, e -> log.add("runtime"));
        bus.publishEvent(new PostCreatedEvent(new Post("x")));

        assertEquals(2, log.size());
    }

    @Test
    void unsubscribeRemovesRuntimeSubscriber() {
        List<String> log = new ArrayList<>();
        EventBus bus = EventBus.create(Freeway.create());
        Subscription<PostCreatedEvent> sub = bus.subscribeEvent(PostCreatedEvent.class, e -> log.add("x"));
        bus.unsubscribe(sub);

        bus.publishEvent(new PostCreatedEvent(new Post("x")));
        assertTrue(log.isEmpty());
    }

    @Test
    void deadEventFiresWhenNoSubscribers() {
        List<DeadEvent> deads = new ArrayList<>();
        Container container = Freeway.create(
            binder -> binder.contribute(EventSubscriber.class).add(
                EventSubscriber.ofEvent(DeadEvent.class, (Consumer<DeadEvent>) deads::add))
        );

        EventBus.create(container).publishEvent(new PostCreatedEvent(new Post("orphan")));

        assertEquals(1, deads.size());
        assertInstanceOf(PostCreatedEvent.class, deads.get(0).event());
    }

    @Test
    void deadEventDoesNotSelfLoop() {
        List<DeadEvent> deads = new ArrayList<>();
        Container container = Freeway.create(
            binder -> binder.contribute(EventSubscriber.class).add(
                EventSubscriber.ofEvent(DeadEvent.class, (Consumer<DeadEvent>) deads::add))
        );

        EventBus.create(container).publishEvent(new PostCreatedEvent(new Post("x")));
        assertEquals(1, deads.size());
    }

    @Test
    void deadEventPayloadOnTheTopicChannelDoesNotSpawnASecondDeadEvent() {
        // The CLASS channel has this guard already (see deadEventDoesNotSelfLoop);
        // the TOPIC channel now says the same thing. Publishes ride the CLASS
        // channel internally, so the subscriber below sees every diagnostic.
        List<DeadEvent> deads = new ArrayList<>();
        Container container = Freeway.create(
            binder -> binder.contribute(EventSubscriber.class).add(
                EventSubscriber.ofEvent(DeadEvent.class, (Consumer<DeadEvent>) deads::add))
        );
        EventBus bus = EventBus.create(container);

        bus.publishTopic("orphan.topic", "no topic subscribers yet");
        assertEquals(1, deads.size(), "a zero-subscriber topic publish reports one diagnostic");

        bus.publishTopic("orphan.topic", deads.get(0));
        assertEquals(1, deads.size(),
            "publishing the diagnostic itself must not produce a second one");
    }

    @Test
    void subclassEventReachesSuperclassSubscribers() {
        // A subscriber declared on a parent type receives subtype event.
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> binder.contribute(EventSubscriber.class).add(
                EventSubscriber.ofEvent(PostCreatedEvent.class, e -> log.add("parent")))
        );
        EventBus bus = EventBus.create(container);

        bus.publishEvent(new SpecialPostCreatedEvent(new Post("x")));

        assertEquals(List.of("parent"),
            log, "a subtype event must be delivered to superclass subscribers");
        bus.close();
    }

    @Test
    void superclassEventDoesNotReachSubclassSubscribers() {
        // A subscriber declared on a subtype must NOT receive parent event.
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> binder.contribute(EventSubscriber.class).add(
                EventSubscriber.ofEvent(SpecialPostCreatedEvent.class, e -> log.add("child")))
        );
        EventBus bus = EventBus.create(container);

        bus.publishEvent(new PostCreatedEvent(new Post("x")));

        assertEquals(0, log.size(),
            "a parent event must not reach subtype subscribers");
        bus.close();
    }

    @Test
    void superclassSubscriberSuppressesDeadEventForSubclass() {
        // Regression: exact-match dispatch reported DeadEvent for subtype
        // event even when a superclass subscriber existed.
        List<Object> received = new ArrayList<>();
        Container container = Freeway.create(
            binder -> binder.contribute(EventSubscriber.class).add(
                EventSubscriber.ofEvent(PostCreatedEvent.class, e -> received.add("event")))
        );
        EventBus bus = EventBus.create(container);

        bus.publishEvent(new SpecialPostCreatedEvent(new Post("x")));

        assertEquals(List.of("event"), received,
            "a superclass subscriber must suppress the DeadEvent for a subtype event");
        bus.close();
    }

    @Test
    void subscriberExceptionDoesNotBlockOthers() {
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> {
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> {
                        throw new RuntimeException("boom");
                    }));
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> log.add("survive")));
            }
        );

        EventBus.create(container).publishEvent(new PostCreatedEvent(new Post("x")));

        assertEquals(1, log.size());
        assertEquals("survive", log.get(0));
    }

    @Test
    void subscriberErrorDoesNotEscapePublish() {
        // Regression: the handler loop caught only Exception, so an Error
        // (AssertionError, OOM, ...) from one subscriber escaped publish() and
        // skipped the remaining subscribers. Errors must be isolated and
        // counted exactly like exceptions.
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> {
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> {
                        throw new AssertionError("boom");
                    }));
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> log.add("survive")));
            }
        );
        EventBus bus = EventBus.create(container);

        assertDoesNotThrow(() -> bus.publishEvent(new PostCreatedEvent(new Post("x"))),
            "a subscriber Error must not escape publish()");

        assertEquals(List.of("survive"), log,
            "the other subscribers must still receive the event after an Error");
        assertEquals(1, bus.stats().subscriberFailures(),
            "the Error must be counted as a subscriber failure");
        bus.close();
    }

    @Test
    void runtimeSubscriberErrorDoesNotEscapePublish() {
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> binder.contribute(EventSubscriber.class).add(
                EventSubscriber.ofEvent(PostCreatedEvent.class, (Consumer<PostCreatedEvent>) e -> log.add("survive")))
        );
        EventBus bus = EventBus.create(container);
        bus.subscribeEvent(PostCreatedEvent.class, e -> {
            throw new AssertionError("boom");
        });

        assertDoesNotThrow(() -> bus.publishEvent(new PostCreatedEvent(new Post("x"))));
        assertEquals(List.of("survive"), log);
        assertEquals(1, bus.stats().subscriberFailures());
        bus.close();
    }

    @Test
    void topicSubscriberErrorDoesNotEscapePublish() {
        List<String> log = new ArrayList<>();
        Container container = Freeway.create(
            binder -> {
                binder.contribute(EventSubscriber.class)
                    .add(EventSubscriber.ofTopic("topic", p -> {
                        throw new AssertionError("boom");
                    }));
                binder.contribute(EventSubscriber.class)
                    .add(EventSubscriber.ofTopic("topic", p -> log.add((String) p)));
            }
        );
        EventBus bus = EventBus.create(container);

        assertDoesNotThrow(() -> bus.publishTopic("topic", "payload"),
            "a topic subscriber Error must not escape publish()");
        assertEquals(List.of("payload"), log);
        assertEquals(1, bus.stats().subscriberFailures());
        bus.close();
    }

    @Test
    void subscriberExceptionDoesNotTriggerDeadEventForClassPublish() {
        List<DeadEvent> deads = new ArrayList<>();
        Container container = Freeway.create(
            binder -> {
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(PostCreatedEvent.class, e -> {
                        throw new RuntimeException("boom");
                    }));
                binder.contribute(EventSubscriber.class).add(
                    EventSubscriber.ofEvent(DeadEvent.class, (Consumer<DeadEvent>) deads::add));
            }
        );

        EventBus.create(container).publishEvent(new PostCreatedEvent(new Post("x")));

        assertTrue(deads.isEmpty());
    }

    @Test
    void closeClearsRuntimeSubscribers() {
        List<String> log = new ArrayList<>();
        Container container = Freeway.create();

        EventBus bus = EventBus.create(container);
        bus.subscribeEvent(PostCreatedEvent.class, e -> log.add("x"));
        bus.close();

        // Publishing to a closed bus is a programming error — fail fast.
        assertThrows(IllegalStateException.class,
            () -> bus.publishEvent(new PostCreatedEvent(new Post("x"))));
        assertTrue(log.isEmpty());
    }

    @Test
    void hierarchyMatchesKeepModuleContributionAndRuntimeSubscriptionOrder() {
        List<String> moduleLog = new ArrayList<>();
        List<String> runtimeLog = new ArrayList<>();
        try (Container container = Freeway.create(binder -> {
            binder.contribute(EventSubscriber.class)
                .add("parent", EventSubscriber.ofEvent(
                    PostCreatedEvent.class, e -> moduleLog.add("parent")));
            binder.contribute(EventSubscriber.class)
                .add("child", EventSubscriber.ofEvent(
                    SpecialPostCreatedEvent.class, e -> moduleLog.add("child")));
        })) {
            EventBus bus = container.get(EventBus.class);
            bus.subscribeEvent(PostCreatedEvent.class, e -> runtimeLog.add("parent"));
            bus.subscribeEvent(SpecialPostCreatedEvent.class, e -> runtimeLog.add("child"));

            bus.publishEvent(new SpecialPostCreatedEvent(new Post("x")));

            assertEquals(List.of("parent", "child"), moduleLog,
                "a supertype module subscriber must not jump behind a later direct subscriber");
            assertEquals(List.of("parent", "child"), runtimeLog,
                "runtime subscriptions must keep subscription order across matched types");
        }
    }
}
