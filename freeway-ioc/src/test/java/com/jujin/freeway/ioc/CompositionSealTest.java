package com.jujin.freeway.ioc;

import com.jujin.freeway.ioc.extension.Contribution;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Composition writes are one-shot: after the container is built, both the
 * contribution DSL's deferred overloads and a held Binder must refuse instead
 * of dropping values or poisoning the extension read gate.
 */
class CompositionSealTest {

    interface Entry {
    }

    static final class EntryImpl implements Entry {
    }

    @Test
    void lateAddDeferredIsRejectedWithoutPoisoningExtensionReads() {
        AtomicReference<Contribution<Entry>> held = new AtomicReference<>();
        try (Container container = Freeway.create(binder -> {
            held.set(binder.contribute(Entry.class));
            binder.contribute(Entry.class).add("initial", new EntryImpl());
        })) {
            assertEquals(1, container.extension(Entry.class).all().size());

            IllegalStateException classFailure = assertThrows(IllegalStateException.class,
                () -> held.get().addDeferred(EntryImpl.class));
            assertTrue(classFailure.getMessage().contains("composition"),
                classFailure.getMessage());

            IllegalStateException factoryFailure = assertThrows(IllegalStateException.class,
                () -> held.get().addDeferred("late", c -> new EntryImpl()));
            assertTrue(factoryFailure.getMessage().contains("composition"),
                factoryFailure.getMessage());

            assertEquals(1, container.extension(Entry.class).all().size(),
                "a rejected late addDeferred must not alter the store or its read gate");
            assertEquals(1, container.extension(Entry.class).asMap().size());
        }
    }

    @Test
    void lateBinderBindAndContributeAreRejected() {
        AtomicReference<Binder> held = new AtomicReference<>();
        try (Container container = Freeway.create(binder -> held.set(binder))) {
            assertThrows(IllegalStateException.class,
                () -> held.get().bind(String.class));
            assertThrows(IllegalStateException.class,
                () -> held.get().contribute(String.class));
        }
    }
}
