package com.jujin.freeway.cloud.member;

import com.jujin.freeway.cloud.discovery.ReadinessAwareRegistry;
import com.jujin.freeway.cloud.discovery.ServiceDeclaration;
import com.jujin.freeway.cloud.discovery.ServiceEndpoint;
import com.jujin.freeway.cloud.discovery.ServiceHealth;
import com.jujin.freeway.cloud.discovery.ServiceInstance;
import com.jujin.freeway.cloud.discovery.ServiceRegistry;
import com.jujin.freeway.cloud.health.CloudHealthContributor;
import com.jujin.freeway.http.HealthResult;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.ModuleEx;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Readiness-gate lifecycle: recovery after a lost lease, and no ready write after close. */
class MemberReadinessGateTest {

    private static final ServiceInstance INSTANCE = ServiceInstance.of(
        "svc", "i1", ServiceEndpoint.of("http", "127.0.0.1", 8080));

    @Test
    void theGateIsReArmedAfterALostLeaseDuringAnUnhealthyWindow() throws Exception {
        Registry registry = new Registry();
        MutableHealth health = new MutableHealth();
        try (Container container = Freeway.create(
                new TestMemberModule(registry, health))) {
            MemberHook hook = new MemberHook(new MemberState(), Duration.ofMillis(30));
            hook.start(container);
            try {
                health.healthy.set(true);
                assertTrue(await(() -> registry.isReady("i1")),
                    "the initial gate must publish ready after warm-up");

                health.healthy.set(false);
                registry.evict("i1");
                assertTrue(await(() -> registry.isPresent("i1") && !registry.isReady("i1")),
                    "a lost lease during an unhealthy window re-registers as starting");

                health.healthy.set(true);
                assertTrue(await(() -> registry.isReady("i1")),
                    "the re-armed gate must publish ready after dependency recovery");
            } finally {
                hook.stop(container);
            }
        }
    }

    @Test
    void aClosedGateNeverMarksReadyAfterCloseBegan() throws Exception {
        Registry registry = new Registry();
        BlockingHealth health = new BlockingHealth();
        ReadinessGate gate = ReadinessGate.arm(
            List.of(health), registry, List.of(INSTANCE), new MemberState());
        assertNotNull(gate, "the initial unhealthy check arms a waiting gate");
        gate.start();

        assertTrue(health.secondCheckStarted.await(5, TimeUnit.SECONDS),
            "the gate thread must reach its second check");
        Thread closer = Thread.startVirtualThread(gate::close);
        assertTrue(health.interruptSeen.await(5, TimeUnit.SECONDS),
            "close() must interrupt the waiting gate");
        health.release.set(true);
        closer.join(5_000);

        assertFalse(registry.markedReadyTrue.get(),
            "a gate closed while checks were in flight must not publish ready afterwards");
    }

    @Test
    void stopDoesNotWaitForAReadinessCheckHoldingTheRegistrationLock() throws Exception {
        Registry registry = new Registry();
        BlockingAfterFirstHealth health = new BlockingAfterFirstHealth();
        try (Container container = Freeway.create(new TestMemberModule(registry, health))) {
            MemberHook hook = new MemberHook(new MemberState(), Duration.ofHours(1));
            hook.start(container);

            health.block.set(true);
            registry.evict("i1");
            Thread beat = Thread.startVirtualThread(hook::heartbeat);
            assertTrue(health.entered.await(5, TimeUnit.SECONDS),
                "the heartbeat must be inside the readiness check");

            Thread stopper = Thread.startVirtualThread(() -> hook.stop(container));
            boolean stopped;
            try {
                stopper.join(2_000);
                stopped = !stopper.isAlive();
            } finally {
                health.release.set(true);
            }
            assertTrue(stopped,
                "stop() must not wait for a blocked readiness check holding the registration lock");
            beat.join(5_000);
            stopper.join(5_000);
            assertFalse(registry.isPresent("i1"),
                "a heartbeat that resumes after stop() must not re-register the instance");
        }
    }

    private static boolean await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 6_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private static final class Registry implements ReadinessAwareRegistry {
        private record State(boolean ready) {}

        private final Map<String, State> entries = new ConcurrentHashMap<>();
        final AtomicBoolean markedReadyTrue = new AtomicBoolean();

        @Override
        public void register(ServiceInstance instance) {
            register(instance, ServiceHealth.up());
        }

        @Override
        public void register(ServiceInstance instance, ServiceHealth health) {
            entries.put(instance.instanceId(), new State(health.ready()));
        }

        @Override
        public boolean renew(String serviceId, String instanceId) {
            return entries.containsKey(instanceId);
        }

        @Override
        public void unregister(ServiceInstance instance) {
            entries.remove(instance.instanceId());
        }

        @Override
        public void markReady(ServiceInstance instance, boolean ready) {
            if (ready) {
                markedReadyTrue.set(true);
            }
            entries.computeIfPresent(instance.instanceId(),
                (id, state) -> new State(ready));
        }

        void evict(String instanceId) {
            entries.remove(instanceId);
        }

        boolean isPresent(String instanceId) {
            return entries.containsKey(instanceId);
        }

        boolean isReady(String instanceId) {
            State state = entries.get(instanceId);
            return state != null && state.ready();
        }
    }

    private static final class MutableHealth implements CloudHealthContributor {
        final AtomicBoolean healthy = new AtomicBoolean();

        @Override
        public String name() {
            return "test";
        }

        @Override
        public HealthResult check() {
            return healthy.get() ? HealthResult.ok() : HealthResult.unhealthy("warming");
        }
    }

    private static final class BlockingHealth implements CloudHealthContributor {
        final AtomicBoolean release = new AtomicBoolean();
        final AtomicBoolean started = new AtomicBoolean();
        final CountDownLatch secondCheckStarted = new CountDownLatch(1);
        final CountDownLatch interruptSeen = new CountDownLatch(1);
        private int calls;

        @Override
        public String name() {
            return "blocking";
        }

        @Override
        public HealthResult check() {
            if (++calls == 1) {
                return HealthResult.unhealthy("not yet");
            }
            if (started.compareAndSet(false, true)) {
                secondCheckStarted.countDown();
            }
            while (!release.get()) {
                if (Thread.currentThread().isInterrupted()) {
                    interruptSeen.countDown();
                }
                Thread.onSpinWait();
            }
            return HealthResult.ok();
        }
    }

    private record TestMemberModule(Registry registry, CloudHealthContributor health) implements ModuleEx {
        @Override
        public void bind(Binder binder) {
            binder.bind(ServiceRegistry.class).to(container -> registry);
            binder.contribute(ServiceDeclaration.class)
                .add("test-declaration", container -> INSTANCE);
            binder.contribute(CloudHealthContributor.class)
                .add("test-health", health);
        }
    }

    /** Stays healthy during boot, then blocks inside check() until released. */
    private static final class BlockingAfterFirstHealth implements CloudHealthContributor {
        final AtomicBoolean block = new AtomicBoolean();
        final AtomicBoolean release = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1);

        @Override
        public String name() {
            return "blocking-after-first";
        }

        @Override
        public HealthResult check() {
            if (block.get()) {
                entered.countDown();
                while (!release.get()) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException ignored) {
                        // Like a real blocking contributor, keep the check
                        // running until its own work finishes.
                    }
                }
            }
            return HealthResult.ok();
        }
    }
}
