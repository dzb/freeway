package com.jujin.freeway.commons.logging;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.ConsoleHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.LogManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JULEnhancerTest {

    @Test
    void envKeyForUsesDefaultPrefix() {
        assertEquals("FREEWAY_LOG_LEVEL",
            JULEnhancer.envKeyFor("freeway.log.level"));
        assertEquals("FREEWAY_LOG_FILE_MAX_SIZE",
            JULEnhancer.envKeyFor("freeway.log.file.max.size"));
        assertEquals("FREEWAY_LOG_COLOR",
            JULEnhancer.envKeyFor("freeway.log.color"));
    }

    @Test
    void envKeyForHonorsCustomPrefix() {
        String prev = System.getProperty("freeway.env.prefix");
        try {
            System.setProperty("freeway.env.prefix", "APP_");
            // Custom prefix wraps the full key: APP_FREEWAY_LOG_LEVEL →
            // (cascade, strip APP_) FREEWAY_LOG_LEVEL → freeway.log.level.
            assertEquals("APP_FREEWAY_LOG_LEVEL",
                JULEnhancer.envKeyFor("freeway.log.level"));
            assertEquals("APP_FREEWAY_LOG_COLOR",
                JULEnhancer.envKeyFor("freeway.log.color"));
        } finally {
            if (prev == null) {
                System.clearProperty("freeway.env.prefix");
            } else {
                System.setProperty("freeway.env.prefix", prev);
            }
        }
    }

    @Test
    void sysOrEnvUsesTheSharedF2PropertyAliases() {
        String canonical = System.getProperty("freeway.log.color");
        String lower = System.getProperty("f2.log.color");
        String upper = System.getProperty("F2.log.color");
        try {
            System.clearProperty("freeway.log.color");
            System.clearProperty("f2.log.color");
            System.clearProperty("F2.log.color");

            System.setProperty("f2.log.color", "always");
            assertEquals("always", JULEnhancer.sysOrEnv("freeway.log.color"));
            System.clearProperty("f2.log.color");
            System.setProperty("F2.log.color", "never");
            assertEquals("never", JULEnhancer.sysOrEnv("freeway.log.color"));

            System.setProperty("freeway.log.color", "canonical");
            assertThrows(IllegalArgumentException.class,
                () -> JULEnhancer.sysOrEnv("freeway.log.color"),
                "canonical and alias properties in one channel are a duplicate, as in EnvKeys");
        } finally {
            restore("freeway.log.color", canonical);
            restore("f2.log.color", lower);
            restore("F2.log.color", upper);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    // ── regression: named file handlers are deduplicated by path ────

    @Test
    void applyNamedFileConfigsDoesNotDoubleAttach(@TempDir Path tempDir)
            throws IOException {
        String[] keys = {
            "freeway.log.file",
            "freeway.log.files",
            "freeway.log.file.dedup.path",
            "freeway.log.file.dedup.logger",
            "freeway.log.file.dedup.level",
            "freeway.log.file.dedup.flush-interval"
        };
        Path logFile = tempDir.resolve("dedup.log");
        System.setProperty("freeway.log.file", "off");
        System.setProperty("freeway.log.files", "dedup");
        System.setProperty("freeway.log.file.dedup.path", logFile.toString());
        System.setProperty("freeway.log.file.dedup.logger", "com.example.dedup");
        System.setProperty("freeway.log.file.dedup.level", "ALL");
        System.setProperty("freeway.log.file.dedup.flush-interval", "0");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();

            Logger target = Logger.getLogger("com.example.dedup");
            assertEquals(1, countFileHandlers(target),
                "configure() should attach exactly one handler");

            // Re-application after startup must not attach a second handler
            // for the same file — including repeated calls.
            JULEnhancer.applyNamedFileConfigs();
            JULEnhancer.applyNamedFileConfigs();
            assertEquals(1, countFileHandlers(target),
                "applyNamedFileConfigs() must not double-attach");

            // Each record must be written exactly once (5 records → 5 lines).
            for (int i = 0; i < 5; i++) {
                target.log(Level.INFO, "dedup message " + i);
            }
            assertEquals(5, Files.readString(logFile).lines().count(),
                "Records must be written exactly once, not doubled");
        } finally {
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    @Test
    void applyNamedFileConfigsReattachesClearedHandler(@TempDir Path tempDir)
            throws IOException {
        String[] keys = {
            "freeway.log.file",
            "freeway.log.files",
            "freeway.log.file.reattach.path",
            "freeway.log.file.reattach.logger",
            "freeway.log.file.reattach.level",
            "freeway.log.file.reattach.flush-interval"
        };
        Path logFile = tempDir.resolve("reattach.log");
        String loggerName = "com.example.reattach";
        Logger target = Logger.getLogger(loggerName);
        target.setLevel(null);
        System.setProperty("freeway.log.file", "off");
        System.setProperty("freeway.log.files", "reattach");
        System.setProperty("freeway.log.file.reattach.path", logFile.toString());
        System.setProperty("freeway.log.file.reattach.logger", loggerName);
        System.setProperty("freeway.log.file.reattach.level", "WARNING");
        System.setProperty("freeway.log.file.reattach.flush-interval", "0");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();
            JULFileHandler original = firstFileHandler(target);
            assertNotNull(original);

            // Simulate a LogManager.reset() clearing the logger: the handler is
            // detached and closed.
            target.removeHandler(original);
            original.close();
            assertTrue(original.isClosed());
            assertEquals(0, countFileHandlers(target));

            JULEnhancer.applyNamedFileConfigs();
            JULFileHandler reattached = firstFileHandler(target);
            assertNotNull(reattached,
                "late re-attachment must restore a cleared named-file handler");
            assertNotSame(original, reattached);
            assertEquals(1, countFileHandlers(target));

            target.info("reattach-info");
            target.warning("reattach-warn");
            String content = Files.readString(logFile);
            assertFalse(content.contains("reattach-info"), content);
            assertTrue(content.contains("reattach-warn"), content);

            JULEnhancer.applyNamedFileConfigs();
            assertEquals(1, countFileHandlers(target),
                "repeated re-attachment must not duplicate the handler");
        } finally {
            target.setLevel(null);
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    private static int countFileHandlers(Logger logger) {
        int count = 0;
        for (Handler h : logger.getHandlers()) {
            if (h instanceof JULFileHandler) {
                count++;
            }
        }
        return count;
    }

    private static JULFileHandler firstFileHandler(Logger logger) {
        for (Handler h : logger.getHandlers()) {
            if (h instanceof JULFileHandler fh) {
                return fh;
            }
        }
        return null;
    }

    private static int occurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    // ── regression: same file on two loggers shares ONE handler ────

    @Test
    void twoNamedFilesOnSamePathShareOneHandler(@TempDir Path tempDir)
            throws IOException {
        String[] keys = {
            "freeway.log.file",
            "freeway.log.files",
            "freeway.log.file.a.path",
            "freeway.log.file.a.logger",
            "freeway.log.file.a.level",
            "freeway.log.file.a.flush-interval",
            "freeway.log.file.b.path",
            "freeway.log.file.b.logger",
            "freeway.log.file.b.level",
            "freeway.log.file.b.flush-interval"
        };
        Path logFile = tempDir.resolve("shared.log");
        System.setProperty("freeway.log.file", "off");
        System.setProperty("freeway.log.files", "a,b");
        System.setProperty("freeway.log.file.a.path", logFile.toString());
        System.setProperty("freeway.log.file.a.logger", "com.example.a");
        System.setProperty("freeway.log.file.a.level", "ALL");
        System.setProperty("freeway.log.file.a.flush-interval", "0");
        System.setProperty("freeway.log.file.b.path", logFile.toString());
        System.setProperty("freeway.log.file.b.logger", "com.example.b");
        System.setProperty("freeway.log.file.b.level", "ALL");
        System.setProperty("freeway.log.file.b.flush-interval", "0");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();

            Logger a = Logger.getLogger("com.example.a");
            Logger b = Logger.getLogger("com.example.b");
            assertEquals(1, countFileHandlers(a),
                "logger a must have exactly one file handler");
            assertEquals(1, countFileHandlers(b),
                "logger b must have exactly one file handler");
            // Two loggers on one file must share the SAME handler — two
            // independent handlers would rotate the shared file against each
            // other (records silently moved into archives).
            assertSame(firstFileHandler(a), firstFileHandler(b),
                "both loggers must share one handler for one file");

            a.info("from a");
            b.info("from b");
            String content = Files.readString(logFile);
            assertEquals(1, occurrences(content, "from a"),
                "records from logger a must be written exactly once");
            assertEquals(1, occurrences(content, "from b"),
                "records from logger b must be written exactly once");
        } finally {
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    @Test
    void namedFileRotateSettingIsIndependentOfTheDefaultFile(@TempDir Path tempDir)
            throws IOException {
        String[] keys = {
            "freeway.log.file",
            "freeway.log.file.rotate",
            "freeway.log.files",
            "freeway.log.file.audit.path",
            "freeway.log.file.audit.logger",
            "freeway.log.file.audit.rotate"
        };
        Path defaultFile = tempDir.resolve("default-rotate.log");
        Path namedFile = tempDir.resolve("audit-rotate.log");
        System.setProperty("freeway.log.file", defaultFile.toString());
        System.setProperty("freeway.log.file.rotate", "weekly");
        System.setProperty("freeway.log.files", "audit");
        System.setProperty("freeway.log.file.audit.path", namedFile.toString());
        System.setProperty("freeway.log.file.audit.logger", "com.example.audit");
        System.setProperty("freeway.log.file.audit.rotate", "monthly");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();

            JULFileHandler root =
                firstFileHandler(Logger.getLogger(""));
            JULFileHandler audit =
                firstFileHandler(Logger.getLogger("com.example.audit"));
            assertNotNull(root, "the default file handler must be attached");
            assertNotNull(audit, "the named file handler must be attached");
            assertEquals(JULFileHandler.RotatePeriod.WEEKLY, root.rotatePeriod(),
                "the default file uses freeway.log.file.rotate");
            assertEquals(JULFileHandler.RotatePeriod.MONTHLY, audit.rotatePeriod(),
                "a named file must read its own freeway.log.file.<name>.rotate");
        } finally {
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    @Test
    void defaultFileAndNamedFileOnSamePathShareOneHandler(@TempDir Path tempDir)
            throws IOException {
        String[] keys = {
            "freeway.log.file",
            "freeway.log.files",
            "freeway.log.file.a.path",
            "freeway.log.file.a.logger",
            "freeway.log.file.a.level",
            "freeway.log.file.a.flush-interval",
            "freeway.log.file.flush-interval"
        };
        Path logFile = tempDir.resolve("shared-default.log");
        System.setProperty("freeway.log.file", logFile.toString());
        System.setProperty("freeway.log.file.flush-interval", "0");
        System.setProperty("freeway.log.files", "a");
        System.setProperty("freeway.log.file.a.path", logFile.toString());
        System.setProperty("freeway.log.file.a.logger", "com.example.a");
        System.setProperty("freeway.log.file.a.level", "ALL");
        System.setProperty("freeway.log.file.a.flush-interval", "0");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();

            Logger root = Logger.getLogger("");
            Logger a = Logger.getLogger("com.example.a");
            assertEquals(1, countFileHandlers(root),
                "root must have exactly one file handler");
            assertEquals(1, countFileHandlers(a),
                "named logger must have exactly one file handler");
            // Default file and named file aliasing the same path must share
            // the single handler for that file.
            assertSame(firstFileHandler(root), firstFileHandler(a),
                "default and named file on the same path must share one handler");
        } finally {
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    @Test
    void namedFileLevelDoesNotNarrowInheritedFinerRootLevel(@TempDir Path tempDir)
            throws IOException {
        String[] keys = {
            "freeway.log.level",
            "freeway.log.file",
            "freeway.log.files",
            "freeway.log.file.inherit.path",
            "freeway.log.file.inherit.logger",
            "freeway.log.file.inherit.level",
            "freeway.log.file.inherit.flush-interval"
        };
        Path logFile = tempDir.resolve("inherit.log");
        String loggerName = "com.example.inherit.level";
        Logger root = Logger.getLogger("");
        Level previousRoot = root.getLevel();
        Logger target = Logger.getLogger(loggerName);
        target.setLevel(null);
        System.setProperty("freeway.log.level", "FINE");
        System.setProperty("freeway.log.file", "off");
        System.setProperty("freeway.log.files", "inherit");
        System.setProperty("freeway.log.file.inherit.path", logFile.toString());
        System.setProperty("freeway.log.file.inherit.logger", loggerName);
        System.setProperty("freeway.log.file.inherit.level", "WARNING");
        System.setProperty("freeway.log.file.inherit.flush-interval", "0");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();

            Logger logger = Logger.getLogger(loggerName);
            assertNull(logger.getLevel(),
                "a coarser named-file level must not narrow a logger inheriting FINE");
            JULFileHandler handler = firstFileHandler(logger);
            assertNotNull(handler);
            assertEquals(Level.ALL, handler.getLevel(),
                "the shared handler's level must stay broad; filtering is per logger");

            logger.info("inherit-info");
            logger.warning("inherit-warn");
            String content = Files.readString(logFile);
            assertFalse(content.contains("inherit-info"), content);
            assertTrue(content.contains("inherit-warn"), content);
        } finally {
            target.setLevel(null);
            root.setLevel(previousRoot);
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    @Test
    void namedFileLevelDoesNotNarrowSharedDefaultHandler(@TempDir Path tempDir)
            throws IOException {
        String[] keys = {
            "freeway.log.file",
            "freeway.log.file.flush-interval",
            "freeway.log.files",
            "freeway.log.file.a.path",
            "freeway.log.file.a.logger",
            "freeway.log.file.a.level",
            "freeway.log.file.a.flush-interval"
        };
        Path logFile = tempDir.resolve("shared-level.log");
        String namedName = "com.example.shared.alias";
        String otherName = "com.example.shared.other";
        Logger named = Logger.getLogger(namedName);
        Logger other = Logger.getLogger(otherName);
        named.setLevel(null);
        other.setLevel(null);
        System.setProperty("freeway.log.file", logFile.toString());
        System.setProperty("freeway.log.file.flush-interval", "0");
        System.setProperty("freeway.log.files", "a");
        System.setProperty("freeway.log.file.a.path", logFile.toString());
        System.setProperty("freeway.log.file.a.logger", namedName);
        System.setProperty("freeway.log.file.a.level", "WARNING");
        System.setProperty("freeway.log.file.a.flush-interval", "0");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();

            JULFileHandler shared = firstFileHandler(Logger.getLogger(""));
            assertNotNull(shared);
            assertEquals(Level.ALL, shared.getLevel(),
                "a named-file level must not narrow the shared default handler");
            assertSame(shared, firstFileHandler(named));

            named.info("alias-info");
            named.warning("alias-warn");
            other.info("other-info");
            String content = Files.readString(logFile);
            assertFalse(content.contains("alias-info"), content);
            assertTrue(content.contains("alias-warn"), content);
            assertTrue(content.contains("other-info"),
                "the default file must keep INFO records from other loggers: " + content);
        } finally {
            named.setLevel(null);
            other.setLevel(null);
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    @Test
    void twoNamedFilesOnSamePathKeepIndependentLevels(@TempDir Path tempDir)
            throws IOException {
        String[] keys = {
            "freeway.log.file",
            "freeway.log.files",
            "freeway.log.file.a.path",
            "freeway.log.file.a.logger",
            "freeway.log.file.a.level",
            "freeway.log.file.a.flush-interval",
            "freeway.log.file.b.path",
            "freeway.log.file.b.logger",
            "freeway.log.file.b.level",
            "freeway.log.file.b.flush-interval"
        };
        Path logFile = tempDir.resolve("two-levels.log");
        String aName = "com.example.level.a";
        String bName = "com.example.level.b";
        Logger a = Logger.getLogger(aName);
        Logger b = Logger.getLogger(bName);
        a.setLevel(null);
        b.setLevel(null);
        System.setProperty("freeway.log.file", "off");
        System.setProperty("freeway.log.files", "a,b");
        System.setProperty("freeway.log.file.a.path", logFile.toString());
        System.setProperty("freeway.log.file.a.logger", aName);
        System.setProperty("freeway.log.file.a.level", "WARNING");
        System.setProperty("freeway.log.file.a.flush-interval", "0");
        System.setProperty("freeway.log.file.b.path", logFile.toString());
        System.setProperty("freeway.log.file.b.logger", bName);
        System.setProperty("freeway.log.file.b.level", "FINE");
        System.setProperty("freeway.log.file.b.flush-interval", "0");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();

            Logger loggerA = Logger.getLogger(aName);
            Logger loggerB = Logger.getLogger(bName);
            JULFileHandler shared = firstFileHandler(loggerA);
            assertNotNull(shared);
            assertSame(shared, firstFileHandler(loggerB));
            assertEquals(Level.ALL, shared.getLevel(),
                "one alias's level must not narrow the shared handler");

            loggerA.info("a-info");
            loggerA.warning("a-warn");
            loggerB.fine("b-fine");
            loggerB.info("b-info");
            String content = Files.readString(logFile);
            assertFalse(content.contains("a-info"), content);
            assertTrue(content.contains("a-warn"), content);
            assertTrue(content.contains("b-fine"), content);
            assertTrue(content.contains("b-info"), content);
        } finally {
            a.setLevel(null);
            b.setLevel(null);
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    // ── regression: console level only applies to Freeway's handlers ──

    @Test
    void consoleLevelDoesNotOverrideUserConsoleHandler() {
        String[] keys = {
            "freeway.log.console.level",
            "freeway.log.file"
        };
        System.setProperty("freeway.log.console.level", "FINE");
        System.setProperty("freeway.log.file", "off");
        try {
            JULEnhancer.resetForTest();
            Logger root = Logger.getLogger("");
            ConsoleHandler userHandler = new ConsoleHandler();
            userHandler.setLevel(Level.WARNING);
            root.addHandler(userHandler);
            try {
                JULEnhancer.configure();
                assertEquals(Level.WARNING, userHandler.getLevel(),
                    "user-configured ConsoleHandler level must not be overridden");
            } finally {
                root.removeHandler(userHandler);
            }
        } finally {
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    @Test
    void consoleLevelAppliesToFreewayCreatedHandler() {
        String[] keys = {
            "freeway.log.console.level",
            "freeway.log.file"
        };
        System.setProperty("freeway.log.console.level", "FINE");
        System.setProperty("freeway.log.file", "off");
        try {
            JULEnhancer.resetForTest();
            Logger root = Logger.getLogger("");
            // Force LogManager initialization first so configure() does not
            // re-inject the JRE default ConsoleHandler after we remove it,
            // then clear every existing console handler so Freeway creates
            // its own.
            LogManager.getLogManager().getLoggerNames();
            List<Handler> removed = new ArrayList<>();
            for (Handler h : List.of(root.getHandlers())) {
                if (h instanceof ConsoleHandler) {
                    root.removeHandler(h);
                    removed.add(h);
                }
            }
            try {
                JULEnhancer.configure();
                boolean found = false;
                for (Handler h : root.getHandlers()) {
                    if (h instanceof ConsoleHandler) {
                        assertEquals(Level.FINE, h.getLevel(),
                            "Freeway-created ConsoleHandler must get the configured level");
                        found = true;
                    }
                }
                assertTrue(found,
                    "Freeway should create a ConsoleHandler when none exists");
            } finally {
                for (Handler h : removed) {
                    root.addHandler(h);
                }
            }
        } finally {
            for (String key : keys) {
                System.clearProperty(key);
            }
            JULEnhancer.resetForTest();
        }
    }

    // ====================== regression fixes ======================

    @Test
    void envToConfigKeyMapsBothPrefixes() {
        assertEquals("freeway.log.level", JULEnhancer.envToConfigKey("FREEWAY_LOG_LEVEL"));
        assertEquals("com.myapp.audit.level", JULEnhancer.envToConfigKey("COM_MYAPP_AUDIT_LEVEL"));
        assertEquals("path", JULEnhancer.envToConfigKey("PATH"));
        System.setProperty("freeway.env.prefix", "APP_");
        try {
            assertEquals("freeway.log.level", JULEnhancer.envToConfigKey("APP_FREEWAY_LOG_LEVEL"));
            assertNull(JULEnhancer.envToConfigKey("FREEWAY_LOG_LEVEL"),
                "custom prefix: non-prefixed env vars are out of scope");
        } finally {
            System.clearProperty("freeway.env.prefix");
        }
    }

    @Test
    void frameworkLevelKeysDoNotCreatePhantomLoggers() {
        // freeway.log.console.level must configure the console handler, not
        // create a JUL logger named "freeway.log.console".
        System.setProperty("freeway.log.console.level", "INFO");
        System.setProperty("freeway.log.file.audit.level", "FINE");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();
            LogManager lm = LogManager.getLogManager();
            List<String> names = new ArrayList<>();
            var it = lm.getLoggerNames();
            while (it.hasMoreElements()) {
                names.add(it.nextElement());
            }
            assertFalse(names.contains("freeway.log.console"));
            assertFalse(names.contains("freeway.log.file.audit"));
        } finally {
            System.clearProperty("freeway.log.console.level");
            System.clearProperty("freeway.log.file.audit.level");
            JULEnhancer.resetForTest();
        }
    }

    // ── ownership contract: enabled=false must not touch customized handlers ──

    @Test
    void consoleDisabledKeepsCustomizedHandlerRemovesStockOne() {
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        ConsoleHandler custom = new ConsoleHandler();
        Formatter marker = new Formatter() {
            @Override public String format(java.util.logging.LogRecord r) {
                return "custom";
            }
        };
        custom.setFormatter(marker);
        ConsoleHandler stock = new ConsoleHandler();
        root.addHandler(custom);
        root.addHandler(stock);
        System.setProperty("freeway.log.console.enabled", "false");
        System.setProperty("freeway.log.file", "off");
        try {
            JULEnhancer.resetForTest();
            JULEnhancer.configure();

            boolean customKept = false;
            for (Handler h : root.getHandlers()) {
                if (h == custom) {
                    customKept = true;
                }
            }
            assertTrue(customKept,
                "a customized ConsoleHandler is user configuration and survives enabled=false");
            for (Handler h : root.getHandlers()) {
                assertFalse(h == stock,
                    "stock ConsoleHandlers are JVM defaults and are removed by enabled=false");
            }
        } finally {
            root.removeHandler(custom);
            for (Handler h : root.getHandlers()) {
                if (h == stock) {
                    root.removeHandler(stock);
                }
            }
            System.clearProperty("freeway.log.console.enabled");
            System.clearProperty("freeway.log.file");
            JULEnhancer.resetForTest();
        }
    }

    // ── env reverse mapping keeps hyphens verbatim ──────────────────

    @Test
    void envToConfigKeyKeepsHyphensInPlace() {
        // Only '_' is the separator (what envKeyFor produces for a key's dots).
        // A hyphen is part of the key name: folding it to '.' would make
        // FREEWAY_LOG_FILE_MAX_SIZE look like the dashed key and route a value
        // to the wrong one.
        assertEquals("freeway.log.file.max-size",
            JULEnhancer.envToConfigKey("FREEWAY_LOG_FILE_MAX-SIZE"));
        assertEquals("com.my-app.level",
            JULEnhancer.envToConfigKey("COM_MY-APP_LEVEL"));
        assertNotEquals("freeway.log.file.max-size",
            JULEnhancer.envToConfigKey("FREEWAY_LOG_FILE_MAX_SIZE"),
            "the underscore spelling addresses max.size, a different key");
    }

    @Test
    void invalidValueIsReportedAndReplacedByTheDefault() {
        // One policy for both readers (bootstrap cascade and a natively
        // registered JULFileHandler): a value that does not parse never throws —
        // that would lose the handler during LogManager instantiation — and is
        // never silent, which is how a typo survives for a week.
        String key = "freeway.log.file.max-size";
        PrintStream originalErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setProperty(key, "100MB");
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        long resolved;
        try {
            resolved = JULEnhancer.propertyValue(
                new Properties(), key, 100L, Long::parseLong);
        } finally {
            System.setErr(originalErr);
            System.clearProperty(key);
        }
        assertEquals(100L, resolved, "an unparsable value falls back to the default");
        String notice = captured.toString(StandardCharsets.UTF_8);
        assertTrue(
            notice.contains(key) && notice.contains("100MB") && notice.contains("100"),
            "the notice names the key, the value and the default used: " + notice
        );
    }
}
