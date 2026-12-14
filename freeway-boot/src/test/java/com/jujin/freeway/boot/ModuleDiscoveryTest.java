package com.jujin.freeway.boot;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.annotation.SubModule;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModuleDiscoveryTest {

    @TempDir
    Path dir;

    @Test
    void discoveredBundleSuppliesItsSubmoduleOnceRegardlessOfOrder() throws Exception {
        Path services = dir.resolve("META-INF/services/com.jujin.freeway.ioc.ModuleEx");
        Files.createDirectories(services.getParent());
        Files.writeString(services, DiscoveredChild.class.getName() + "\n"
            + DiscoveredBundle.class.getName() + "\n");
        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{dir.toUri().toURL()}, ModuleDiscoveryTest.class.getClassLoader())) {
            List<Class<?>> types = new ArrayList<>();
            for (var declaration : ModuleDiscovery.fill(List.of(), loader)) {
                types.add(declaration.type());
            }
            assertTrue(types.contains(DiscoveredBundle.class),
                "the discovered bundle stays in the composition: " + types);
            assertFalse(types.contains(DiscoveredChild.class),
                "its @SubModule child must not also be added as a top-level declaration: " + types);
        }
    }

    @SubModule(DiscoveredChild.class)
    public static final class DiscoveredBundle implements ModuleEx {
        @Override
        public void bind(Binder binder) {
        }
    }

    public static final class DiscoveredChild implements ModuleEx {
        @Override
        public void bind(Binder binder) {
        }
    }
}
