package com.jujin.freeway.boot.internal;

import com.jujin.freeway.ioc.symbol.SymbolProvider;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The override-file tier: later files win, and a key two of them declare is
 * named instead of silently losing one of the two values.
 */
class OverrideFileTierTest {

    /** The file tier's value for {@code key} — the tier the overrides feed. */
    private static String fileValue(AppConfigDefault config, String key) {
        return config.providers().stream()
            .filter(provider -> provider.order() == com.jujin.freeway.ioc.symbol.SymbolProvider.TIER_FILES)
            .findFirst()
            .orElseThrow()
            .lookup(key);
    }

    private static AppConfigDefault of(List<Path> overrideFiles) {
        return new AppConfigDefault(
            new ConfigCascade.Sources(Map.of(), Map.of(), Map.of(), List.of()),
            overrideFiles);
    }

    @Test
    void laterOverrideFileWins(@TempDir Path dir) throws Exception {
        Path first = Files.writeString(dir.resolve("first.properties"), "freeway.db.url=jdbc:first\n");
        Path second = Files.writeString(dir.resolve("second.properties"), "freeway.db.url=jdbc:second\n");
        AppConfigDefault config = of(List.of(first, second));
        try {
            assertEquals("jdbc:second", fileValue(config, "freeway.db.url"));
        } finally {
            config.close();
        }
    }

    @Test
    void duplicateKeyAcrossOverrideFilesIsNamed(@TempDir Path dir) throws Exception {
        Path first = Files.writeString(dir.resolve("first.properties"), "freeway.db.url=jdbc:first\n");
        Path second = Files.writeString(dir.resolve("second.properties"), "freeway.db.url=jdbc:second\n");
        List<String> warnings = captureWarnings(() -> {
            AppConfigDefault config = of(List.of(first, second));
            config.close();
        });
        String duplicate = warnings.stream()
            .filter(w -> w.contains("freeway.db.url"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("expected a duplicate-key warning, got " + warnings));
        assertTrue(duplicate.contains("first.properties") && duplicate.contains("second.properties"),
            "the warning must name both files: " + duplicate);
    }

    @Test
    void documentedBaseFormatAndProfileLadderDoesNotWarnAsDuplicate(
            @TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("application.properties"), "app.port=8080\n");
        Files.writeString(dir.resolve("application.json"), "{\"app.port\": 9090}");
        Files.writeString(dir.resolve("application-dev.properties"), "app.name=dev\n");
        Files.writeString(dir.resolve("application-prod.properties"), "app.name=prod\n");
        List<String> warnings = captureWarnings(() -> {
            AppConfigDefault config = new AppConfigDefault(
                new ConfigCascade.Sources(Map.of(), Map.of(), Map.of(), List.of("dev", "prod")),
                ConfigFilePlan.full(dir, List.of("dev", "prod")));
            config.close();
        });
        assertTrue(warnings.stream().noneMatch(w -> w.contains("app.port") || w.contains("app.name")),
            "documented format/profile precedence must not be reported as opaque duplicates: "
                + warnings);
    }

    @Test
    void profileVariantOverrideIsNotANamedDuplicate(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("application.properties"), "app.name=base\n");
        Files.writeString(dir.resolve("application-dev.properties"), "app.name=variant\n");
        List<String> warnings = captureWarnings(() -> {
            AppConfigDefault config = new AppConfigDefault(
                new ConfigCascade.Sources(Map.of(), Map.of(), Map.of(), List.of("dev")),
                ConfigFilePlan.full(dir, List.of("dev")));
            try {
                assertEquals("variant", fileValue(config, "app.name"));
            } finally {
                config.close();
            }
        });
        assertTrue(warnings.stream().noneMatch(w -> w.contains("app.name")),
            "the profile variant intentionally overrides its base: " + warnings);
    }

    @Test
    void aLogKeyInAnOverrideFileIsNamedAsHavingNoEffect(@TempDir Path dir) throws Exception {
        // The working-directory files are invisible to logging: it reads -D,
        // the environment and the classpath baseline before this tier exists.
        Path file = Files.writeString(
            dir.resolve("application.properties"), "freeway.log.level=DEBUG\n");
        List<String> warnings = captureWarnings(() -> {
            AppConfigDefault config = of(List.of(file));
            config.close();
        });

        String notice = warnings.stream()
            .filter(w -> w.contains("freeway.log.level"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("expected a log-key notice, got " + warnings));
        assertTrue(notice.contains("application.properties"),
            "the notice names the file to fix: " + notice);
        assertTrue(notice.contains("no effect"),
            "and says the value does not reach a logger: " + notice);
    }

    @Test
    void aLogKeyInTheClasspathBaselineIsNotNamedHere(@TempDir Path dir) throws Exception {
        // This class owns the override tier only; the baseline is a channel
        // logging reads, and its class-load-only keys are named by the loader.
        AppConfigDefault config = new AppConfigDefault(
            new ConfigCascade.Sources(Map.of(), Map.of(),
                Map.of("freeway.log.level", "DEBUG"), List.of()),
            List.of());
        try {
            assertEquals("DEBUG", fileValue(config, "freeway.log.level"));
        } finally {
            config.close();
        }
    }

    @Test
    void distinctKeysAcrossOverrideFilesAreSilent(@TempDir Path dir) throws Exception {
        Path first = Files.writeString(dir.resolve("first.properties"), "freeway.db.url=jdbc:first\n");
        Path second = Files.writeString(dir.resolve("second.properties"), "freeway.db.username=sa\n");
        List<String> warnings = captureWarnings(() -> {
            AppConfigDefault config = of(List.of(first, second));
            config.close();
        });
        assertEquals(List.of(), warnings, "no key is declared twice");
    }

    @Test
    void classpathBaselineShadowedByAnOverrideFileIsSilent(@TempDir Path dir) throws Exception {
        // The baseline value is dead by design — externalizing a packaged
        // value is what the override tier is for, so it is not a duplicate.
        Path extra = Files.writeString(dir.resolve("extra.properties"), "freeway.db.url=jdbc:override\n");
        List<String> warnings = captureWarnings(() -> {
            AppConfigDefault config = new AppConfigDefault(
                new ConfigCascade.Sources(Map.of(), Map.of(),
                    Map.of("freeway.db.url", "jdbc:baseline"), List.of()),
                List.of(extra));
            try {
                assertEquals("jdbc:override", fileValue(config, "freeway.db.url"));
            } finally {
                config.close();
            }
        });
        assertEquals(List.of(), warnings, "the baseline is not an override file");
    }

    /** The WARN messages logged under the config's logger while {@code action} runs. */
    private static List<String> captureWarnings(Runnable action) {
        List<Logger> loggers = List.of(
            Logger.getLogger(AppConfigDefault.class.getName()),
            Logger.getLogger(ConfigFilePlan.class.getName()),
            Logger.getLogger(LogKeyNotices.class.getName()));
        List<String> messages = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()
                        && record.getMessage() != null) {
                    messages.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        List<Boolean> parentHandlers = new ArrayList<>(loggers.size());
        for (Logger logger : loggers) {
            parentHandlers.add(logger.getUseParentHandlers());
            logger.setUseParentHandlers(false);
            logger.addHandler(handler);
        }
        try {
            action.run();
        } finally {
            for (int i = 0; i < loggers.size(); i++) {
                loggers.get(i).removeHandler(handler);
                loggers.get(i).setUseParentHandlers(parentHandlers.get(i));
            }
        }
        return messages;
    }

    @Test
    void profileVariantCannotRedeclareTheActivationKey(@TempDir Path dir) throws Exception {
        // A variant's file name IS the selection. If its own freeway.profile
        // surfaced in the file tier it would outrank everything and the
        // resolved value would contradict profiles() — the one thing AppConfig
        // promises cannot happen.
        Path variant = Files.writeString(
            dir.resolve("application-dev.properties"),
            "freeway.profile=prod\napp.name=demo\n");
        AppConfigDefault config = new AppConfigDefault(
            new ConfigCascade.Sources(Map.of(), Map.of(), Map.of(), List.of("dev")),
            new ConfigFilePlan(List.of(
                new ConfigFilePlan.File(variant, ConfigFilePlan.Role.PROFILE_VARIANT))));
        try {
            assertNull(fileValue(config, "freeway.profile"),
                "the variant's own activation key must not surface");
            assertEquals("demo", fileValue(config, "app.name"),
                "every other key in the variant still applies");
            assertEquals(List.of("dev"), config.profiles());
        } finally {
            config.close();
        }
    }

    @Test
    void baseFileKeepsItsActivationKey(@TempDir Path dir) throws Exception {
        // The mirror image: a base file participates in selection, so its
        // freeway.profile is a value the app may read.
        Path base = Files.writeString(
            dir.resolve("application.properties"), "freeway.profile=dev\n");
        AppConfigDefault config = of(List.of(base));
        try {
            assertEquals("dev", fileValue(config, "freeway.profile"));
        } finally {
            config.close();
        }
    }

    @Test
    void unreadableOverrideFileFailsInsteadOfDroppingItsKeys(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("application.properties");
        boolean posix = dir.getFileSystem().supportedFileAttributeViews().contains("posix");
        if (posix && !"root".equals(System.getProperty("user.name"))) {
            Files.writeString(file, "app.name=demo\n");
            Files.setPosixFilePermissions(file, Set.of());
        } else {
            // Windows/root cannot revoke read permission this way; make the
            // read itself fail portably by exceeding the config read cap.
            writeOverReadCap(file);
        }
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> of(List.of(file)));
        assertTrue(ex.getMessage().contains("Unable to load"), ex.getMessage());
        assertTrue(ex.getMessage().contains(file.getFileName().toString()), ex.getMessage());
    }

    private static void writeOverReadCap(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            channel.position(ConfigFilePlan.Reader.MAX_BYTES);
            channel.write(ByteBuffer.wrap(new byte[] {'#'}));
        }
    }

    @Test
    void declaredFileThatDoesNotExistIsNamed(@TempDir Path dir) {
        Path missing = dir.resolve("declared-but-absent.properties");
        List<String> warnings = captureWarnings(() -> {
            AppConfigDefault config = new AppConfigDefault(
                new ConfigCascade.Sources(Map.of(), Map.of(), Map.of(), List.of()),
                new ConfigFilePlan(List.of(
                    new ConfigFilePlan.File(missing, ConfigFilePlan.Role.DECLARED))));
            config.close();
        });
        assertTrue(
            warnings.stream().anyMatch(w -> w.contains("declared-but-absent.properties")),
            "a file named by freeway.config.file that is not there must be named: " + warnings);
    }
    @Test
    void absentDeclaredFileIsWarnedOnceAcrossReloads(@TempDir Path dir) {
        Path missing = dir.resolve("declared-missing-reload.properties");
        ConfigFilePlan plan = new ConfigFilePlan(List.of(
            new ConfigFilePlan.File(missing, ConfigFilePlan.Role.DECLARED)));
        List<String> warnings = captureWarnings(() -> {
            plan.read();
            plan.read();
            plan.read();
        });
        long matching = warnings.stream()
            .filter(w -> w.contains("declared-missing-reload.properties"))
            .count();
        assertEquals(1, matching,
            "a missing declared file must be warned once, not on every hot reload: " + warnings);
    }

}
