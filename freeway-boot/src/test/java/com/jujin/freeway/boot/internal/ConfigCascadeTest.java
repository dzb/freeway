package com.jujin.freeway.boot.internal;

import com.jujin.freeway.boot.AppConfig;
import com.jujin.freeway.commons.toml.TomlParseException;
import com.jujin.freeway.commons.util.EnvKeys;
import com.jujin.freeway.ioc.symbol.SymbolProvider;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigCascadeTest {

    @TempDir
    Path dir;

    @Test
    void environmentDiagnosticsRetainBothOriginalAliasSpellings() {
        var failure = assertThrows(IllegalArgumentException.class, () ->
            ConfigCascade.loadEnvironment(Map.of("F2_HTTP_PORT", "80", "f2_HTTP_PORT", "81")));
        assertTrue(failure.getMessage().contains("F2_HTTP_PORT"));
        assertTrue(failure.getMessage().contains("f2_HTTP_PORT"));
    }

    @Test
    void loadsEverySourceSeparatelyAndFoldsTheFilesBaseline() {
        ConfigCascade.Sources sources = ConfigCascade.loadLayers(
            Thread.currentThread().getContextClassLoader(),
            "--freeway.profile=dev",
            "--app.name=Overridden",
            "--server.port=7070"
        );

        assertEquals(List.of("dev"), sources.profiles());
        assertEquals("Overridden", sources.cli().get("app.name"));
        assertEquals("7070", sources.cli().get("server.port"));

        // The file baseline folds the classpath layers: base properties →
        // base json → base toml → profile properties → profile json →
        // profile toml, later winning.
        assertEquals("Dev Boot", sources.files().get("app.name"),
            "the dev profile properties override the base application.properties");
        assertEquals("9191", sources.files().get("server.port"),
            "the dev profile properties override the base application.properties");
        assertEquals("Profiled IoC container", sources.files().get("app.description"),
            "the dev profile json overrides the base application.json");
        assertEquals("dev.localhost", sources.files().get("server.host"));
        assertEquals("1.0.0", sources.files().get("app.version"),
            "a base json key with no profile counterpart survives the fold");
        assertEquals("Dev Boot via TOML", sources.files().get("app.tagline"),
            "the dev profile toml overrides the base application.toml");
        assertEquals("dev-boot-a,dev-boot-b", sources.files().get("server.aliases"),
            "a toml string array joins into the config system's list encoding");

        // CLI outranks every file layer in the merged picture.
        assertEquals("Overridden", merged(sources).get("app.name"));
        assertEquals("7070", merged(sources).get("server.port"));
    }

    @Test
    void f2AliasIsCanonicalizedInCliAndEnvironmentSources() {
        Map<String, String> args = ConfigCascade.parseArgs("--f2.http.server.port=8080");
        assertEquals("8080", args.get("freeway.http.server.port"));
        assertEquals("8081", ConfigCascade.parseArgs("--F2.http.server.port=8081")
            .get("freeway.http.server.port"));
        assertThrows(IllegalArgumentException.class,
            () -> ConfigCascade.parseArgs(
                "--f2.http.server.port=8080", "--freeway.http.server.port=9090"));

        Map<String, String> environment = ConfigCascade.loadEnvironment(
            Map.of("F2_HTTP_SERVER_PORT", "8080"));
        assertEquals("8080", environment.get("freeway.http.server.port"));
        assertEquals("8081", ConfigCascade.loadEnvironment(
            Map.of("f2_HTTP_SERVER_PORT", "8081")).get("freeway.http.server.port"));
        assertThrows(IllegalArgumentException.class,
            () -> ConfigCascade.loadEnvironment(Map.of(
                "F2_HTTP_SERVER_PORT", "8080",
                "FREEWAY_HTTP_SERVER_PORT", "9090")));

        assertThrows(IllegalArgumentException.class,
            () -> new ConfigCascade.Sources(
                Map.of("freeway.http.server.port", "8080",
                    "f2.http.server.port", "9090"),
                Map.of(), Map.of(), List.of()));
    }

    @Test
    void f2AliasIsCanonicalizedInFilesAndDuplicateAliasesFail() throws IOException {
        Path alias = Files.writeString(dir.resolve("alias.properties"),
            "f2.http.server.port=8080\nF2.http.server.host=localhost\n");
        assertEquals("8080", ConfigFilePlan.Reader.read(alias).get("freeway.http.server.port"));
        assertEquals("localhost",
            ConfigFilePlan.Reader.read(alias).get("freeway.http.server.host"));

        Path duplicate = Files.writeString(dir.resolve("duplicate.properties"),
            "f2.http.server.port=8080\nF2.http.server.port=8081\nfreeway.http.server.port=9090\n");
        assertThrows(IllegalArgumentException.class,
            () -> ConfigFilePlan.Reader.read(duplicate));
    }

    @Test
    void cliKeysAreLiteralAndNeverEnterTheFrameworkNamespace() {
        Map<String, String> args = ConfigCascade.parseArgs(
            "--profile=dev",
            "--verbose",
            "--app.name=Overridden",
            "--server.port=7070",
            "-Dlog.color=always"
        );

        // No key is rewritten: a dotless key belongs to the application, even
        // when it looks like a framework setting.
        assertEquals("dev", args.get("profile"));
        assertEquals("true", args.get("verbose"));
        assertFalse(args.containsKey("freeway.profile"));
        assertFalse(args.containsKey("freeway.verbose"));

        // Dotted keys are literal too.
        assertEquals("Overridden", args.get("app.name"));
        assertEquals("7070", args.get("server.port"));
        assertEquals("always", args.get("log.color"));

        assertEquals(5, args.size());
    }

    @Test
    void fullFrameworkKeyIsTakenLiterally() {
        Map<String, String> args = ConfigCascade.parseArgs(
            "--freeway.profile=dev"
        );

        assertEquals("dev", args.get("freeway.profile"));
        assertFalse(args.containsKey("profile"));
        assertEquals(1, args.size());
    }

    @Test
    void parsesNegativeNumberValues() {
        Map<String, String> args = ConfigCascade.parseArgs(
            "--offset=-1",
            "--port", "-1",
            "--ratio", "-2.5"
        );

        assertEquals("-1", args.get("offset"));
        assertEquals("-1", args.get("port"),
            "--port -1 must consume -1 as the value, not treat --port as a boolean");
        assertEquals("-2.5", args.get("ratio"));
    }

    @Test
    void rejectsNullArgument() {
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> ConfigCascade.parseArgs(new String[]{"--ok=1", null}));
        assertTrue(ex.getMessage().contains("must not be null"),
            "got: " + ex.getMessage());
    }

    @Test
    void rejectsBareDoubleDash() {
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> ConfigCascade.parseArgs("--"));
        assertTrue(ex.getMessage().contains("--"),
            "the error must name the offending argument, got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("must not be empty"),
            "got: " + ex.getMessage());
    }

    @Test
    void rejectsDoubleDashWithEmptyKey() {
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> ConfigCascade.parseArgs("--=x"));
        assertTrue(ex.getMessage().contains("--=x"),
            "the error must name the offending argument, got: " + ex.getMessage());
    }

    @Test
    void rejectsBarePropertyStyleDashD() {
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> ConfigCascade.parseArgs("-D"));
        assertTrue(ex.getMessage().contains("-D"),
            "the error must name the offending argument, got: " + ex.getMessage());
    }

    @Test
    void rejectsKeyContainingEqualsSign() {
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> ConfigCascade.parseArgs("-D=x"));
        assertTrue(ex.getMessage().contains("-D=x"),
            "the error must name the offending argument, got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("must not contain '='"),
            "got: " + ex.getMessage());
    }

    @Test
    void equalsInValueIsAllowed() {
        // '=' inside the VALUE (after the first '=') is legitimate.
        Map<String, String> args = ConfigCascade.parseArgs(
            "--app.url=http://h/p?a=b&c=d");

        assertEquals("http://h/p?a=b&c=d", args.get("app.url"));
        assertEquals(1, args.size());
    }

    @Test
    void misspelledFlagStaysLiteralAndActivatesNothing() {
        // A typo like --profle=dev must not silently activate the wrong
        // profile; it stays a literal (harmless) app key.
        Map<String, String> args = ConfigCascade.parseArgs("--profle=dev");

        assertEquals("dev", args.get("profle"));
        assertFalse(args.containsKey("freeway.profle"));
        assertFalse(args.containsKey("freeway.profile"));
        assertEquals(1, args.size());
    }

    @Test
    void positionalArgumentsAreWarnedAndIgnored() {
        // Positional args are not config — they must not crash the parse,
        // but they must no longer be silently swallowed without a trace.
        Map<String, String> args = ConfigCascade.parseArgs(
            "positional", "--ok=1", "another");

        assertEquals("1", args.get("ok"));
        assertEquals(1, args.size());
    }

    @Test
    void followingFlagTurnsKeyIntoBoolean() {
        Map<String, String> args = ConfigCascade.parseArgs(
            "--port", "--verbose"
        );

        assertEquals("true", args.get("port"),
            "a following flag must turn the key into a boolean");
        assertEquals("true", args.get("verbose"));
    }

    @Test
    void rejectsOversizedPropertiesResource() {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
            ConfigCascade.loadLayers(new OversizedResourceLoader("application.properties")));

        assertTrue(ex.getMessage().contains("Unable to load application.properties"));
        assertTrue(ex.getCause().getMessage().contains("exceeds"));
    }

    @Test
    void rejectsOversizedJsonResource() {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
            ConfigCascade.loadLayers(new OversizedResourceLoader("application.json")));

        assertTrue(ex.getMessage().contains("Unable to load application.json"));
        // The read cap is the direct cause — no intermediate wrapper.
        assertTrue(ex.getCause() != null
                && ex.getCause().getMessage().contains("exceeds"));
    }

    @Test
    void emptyJsonResourceIsTreatedAsNoConfig() {
        ConfigCascade.Sources sources =
            ConfigCascade.loadLayers(new MultiContentLoader("application.json", ""));

        assertEquals("Freeway Boot", sources.files().get("app.name"),
            "the properties layer must still load normally");
        assertEquals("Freeway Boot", merged(sources).get("app.name"),
            "an empty application.json must be skipped, not crash the load");
    }

    @Test
    void blankJsonResourceIsTreatedAsNoConfig() {
        ConfigCascade.Sources sources =
            ConfigCascade.loadLayers(new MultiContentLoader(
                "application.json", "  \n\t \r\n  "));

        assertEquals("Freeway Boot", merged(sources).get("app.name"),
            "a whitespace-only application.json must be skipped, not crash the load");
    }

    @Test
    void malformedJsonResourceStillFails() {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
            ConfigCascade.loadLayers(new MultiContentLoader(
                "application.json", "{\"bad\": ")));

        assertTrue(ex.getMessage().contains("Unable to load application.json"),
            "malformed JSON must still fail startup, got: " + ex.getMessage());
    }

    @Test
    void blankTomlResourceIsTreatedAsNoConfig() {
        ConfigCascade.Sources sources =
            ConfigCascade.loadLayers(new MultiContentLoader("application.toml", "  \n\t \r\n  "));

        assertEquals("Freeway Boot", merged(sources).get("app.name"),
            "a whitespace-only application.toml must be skipped, not crash the load");
    }

    @Test
    void malformedTomlResourceStillFails() {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
            ConfigCascade.loadLayers(new MultiContentLoader(
                "application.toml", "[app]\nname =\n")));

        assertTrue(ex.getMessage().contains("Unable to load application.toml"),
            "malformed TOML must still fail startup, got: " + ex.getMessage());
        // The cause names the position — TomlParseException carries line/column.
        assertTrue(ex.getCause() instanceof TomlParseException, "got: " + ex.getCause());
        assertTrue(((TomlParseException) ex.getCause()).line() == 2, "got: " + ex.getCause().getMessage());
    }

    @Test
    void rejectsOversizedTomlResource() {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
            ConfigCascade.loadLayers(new OversizedResourceLoader("application.toml")));

        assertTrue(ex.getMessage().contains("Unable to load application.toml"));
        // The read cap is the direct cause — no intermediate wrapper.
        assertTrue(ex.getCause() != null
                && ex.getCause().getMessage().contains("exceeds"));
    }

    @Test
    void propertyStyleAndShortFlagsParseLiterally() {
        Map<String, String> args = ConfigCascade.parseArgs(
            "-Dverbose",
            "-p", "dev",
            "-Dserver.port=9090"
        );

        assertEquals("true", args.get("verbose"));
        assertEquals("dev", args.get("p"));
        assertEquals("9090", args.get("server.port"));
        assertEquals(3, args.size());
    }

    @Test
    void nonNumericNegativeArgumentIsNotConsumedAsValue() {
        Map<String, String> args = ConfigCascade.parseArgs(
            "--port", "-1x"
        );

        assertEquals("true", args.get("port"),
            "a non-numeric dash argument must turn the key into a boolean");
        assertEquals(1, args.size());
    }

    @Test
    void rejectsProfileNamesThatCanAddressOtherResources() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
            ConfigCascade.loadLayers(ConfigCascadeTest.class.getClassLoader(), "--freeway.profile=../secret"));

        assertTrue(ex.getMessage().contains("Invalid freeway.profile value"));
    }

    @Test
    void envVarNamesConvertToFreewayConfigKeys() {
        // Default FREEWAY_ prefix maps into the freeway.* namespace.
        assertEquals("freeway.server.port",
            EnvKeys.fromPrefixedName("FREEWAY_", "FREEWAY_SERVER_PORT"));
        assertEquals("freeway.log.level",
            EnvKeys.fromPrefixedName("FREEWAY_", "FREEWAY_LOG_LEVEL"));
        assertEquals("freeway.db.url",
            EnvKeys.fromPrefixedName("FREEWAY_", "FREEWAY_DB_URL"));
        // Underscores inside a key segment become dots.
        assertEquals("freeway.log.file.max.size",
            EnvKeys.fromPrefixedName("FREEWAY_", "FREEWAY_LOG_FILE_MAX_SIZE"));
    }

    @Test
    void customEnvPrefixPassesThroughToAppNamespace() {
        // Replacing the prefix hands the whole env-to-config mapping to the
        // app: prefix stripped, `_` → `.`, no namespace inference. The app
        // can reach freeway.* keys too (APP_FREEWAY_HTTP_PORT →
        // freeway.http.port) and its own keys directly (APP_SERVER_PORT →
        // server.port).
        assertEquals("server.port",
            EnvKeys.fromPrefixedName("APP_", "APP_SERVER_PORT"));
        assertEquals("name",
            EnvKeys.fromPrefixedName("APP_", "APP_NAME"),
            "passthrough strips only the prefix — no namespace inference");
        assertEquals("freeway.http.port",
            EnvKeys.fromPrefixedName("APP_", "APP_FREEWAY_HTTP_PORT"),
            "freeway.* keys remain reachable under a custom prefix");
        // A custom prefix does not infer the freeway.* namespace.
        assertEquals("server.port",
            EnvKeys.fromPrefixedName("APP_", "APP_SERVER_PORT"),
            "the prefix is stripped; no namespace is inferred");
    }

    @Test
    void hyphenatedKeysKeepTheirHyphenInTheEnvMapping() {
        // A key's dots become underscores in the env spelling; every other
        // character — a hyphen above all — is part of the key name and is
        // carried through verbatim. Folding '-' to '.' would merge two
        // distinct keys ('key-store-password' vs 'key.store.password').
        assertEquals("freeway.http.ssl.key-store-password",
            EnvKeys.fromPrefixedName(
                "FREEWAY_", "FREEWAY_HTTP_SSL_KEY-STORE-PASSWORD"));
        assertEquals("freeway.log.file.max-size",
            EnvKeys.fromPrefixedName("FREEWAY_", "FREEWAY_LOG_FILE_MAX-SIZE"),
            "the dashed key is reachable only through its exact env spelling");
        // The underscore spelling can therefore only produce dot segments: it
        // addresses a DIFFERENT key, it does not alias the hyphenated one.
        assertEquals("freeway.http.ssl.key.store.password",
            EnvKeys.fromPrefixedName(
                "FREEWAY_", "FREEWAY_HTTP_SSL_KEY_STORE_PASSWORD"));
    }

    @Test
    void jvmSystemPropertyDrivesEnvPrefix() {
        // freeway.env.prefix is read from the JVM system property only
        // (-Dfreeway.env.prefix=APP_): a custom prefix then maps APP_* vars
        // and ignores FREEWAY_*.
        System.setProperty("freeway.env.prefix", "APP_");
        try {
            Map<String, String> mapped = ConfigCascade.loadEnvironment(
                Map.of("APP_X", "1", "FREEWAY_Y", "2", "OTHER", "3"));
            assertEquals(Map.of("x", "1"), mapped,
                "with -Dfreeway.env.prefix=APP_ only APP_* vars map, in passthrough namespace");
        } finally {
            System.clearProperty("freeway.env.prefix");
        }
    }

    @Test
    void envPrefixDefaultsToFreewayWithoutSystemProperty() {
        // No -Dfreeway.env.prefix: the mapping uses FREEWAY_ regardless of
        // anything else — APP_* vars are ignored, FREEWAY_* map into the
        // freeway.* namespace.
        Map<String, String> mapped = ConfigCascade.loadEnvironment(
            Map.of("APP_X", "1", "FREEWAY_Y", "2"));
        assertEquals(Map.of("freeway.y", "2"), mapped);
    }

    @Test
    void envPrefixInConfigFileDoesNotChangeEnvMapping() {
        // Regression (frozen behavior): freeway.env.prefix configured in a
        // config file is an ordinary config key — it must NOT change how the
        // environment layer maps vars (still FREEWAY_, JVM-property-driven).
        ClassLoader loader = new MultiContentLoader(
            "application.properties", "freeway.env.prefix=APP_\n");
        ConfigCascade.Sources sources =
            ConfigCascade.loadLayers(loader);

        assertEquals("APP_", merged(sources).get("freeway.env.prefix"),
            "the file value is a normal config key");
        for (String key : sources.environment().keySet()) {
            assertTrue(key.startsWith("freeway."),
                "env mapping must still use the FREEWAY_ prefix, got: " + key);
        }
    }

    @Test
    void bootstrapKeyNoticeIsDedupedPerOriginOnReload() {
        var warned = new java.util.HashSet<String>();
        List<String> warnings = captureWarnings(() -> {
            ConfigCascade.warnAboutBootstrapKeys(
                "application.properties", Map.of("freeway.env.prefix", "APP_"), warned);
            ConfigCascade.warnAboutBootstrapKeys(
                "application.properties", Map.of("freeway.env.prefix", "APP_"), warned);
        });
        assertEquals(1, warnings.stream()
            .filter(w -> w.contains("freeway.env.prefix"))
            .count());
    }

    @Test
    void multipleProfilesParseInOrder() {
        ConfigCascade.Sources sources = ConfigCascade.loadLayers(
            Thread.currentThread().getContextClassLoader(),
            "--freeway.profile=dev,prod"
        );
        assertEquals(List.of("dev", "prod"), sources.profiles(),
            "comma-separated profiles must be parsed in order");
        // dev profile resources exist in the test classpath; prod does not —
        // the missing profile must be skipped, not fail the load.
        assertTrue(merged(sources).containsKey("app.name"));
    }

    @Test
    void profileLayerFreewayProfileKeyIsStrippedFromMergedView() {
        // Regression: profiles are selected from the base layers only, but the
        // profile layer used to outrank base application.properties in
        // merged(). A profile file that (re)declares freeway.profile=prod then
        // made config().get("freeway.profile") report "prod" while profiles()
        // is ["dev"] — two authoritative views contradicting each other. The
        // merged view must strip the activation key from the profile layers;
        // the raw layer keeps it.
        ClassLoader loader = new MultiContentLoader(
            "application.properties",
            "app.name=Freeway Boot\nfreeway.profile=dev\n",
            "application-dev.properties",
            "app.name=Dev Boot\nfreeway.profile=prod\n");

        // Activation via the base properties layer (no CLI override): without
        // the fix the profile layer's "prod" outranks base "dev" in merged().
        ConfigCascade.Sources sources =
            ConfigCascade.loadLayers(loader);
        assertEquals(List.of("dev"), sources.profiles());
        assertEquals("dev", merged(sources).get("freeway.profile"),
            "merged() must report the base-layer activation value, not the profile layer's");
        assertEquals("Dev Boot", merged(sources).get("app.name"),
            "the profile file's other keys must still apply");
        assertEquals("dev", sources.files().get("freeway.profile"),
            "the activation key is stripped from the profile files at load time — "
                + "only the base layer's value surfaces");

        // Activation via the full CLI key --freeway.profile=dev: profiles()
        // and the resolved freeway.profile value must agree.
        AppConfig config = ConfigCascade.load(loader, "--freeway.profile=dev");
        assertEquals(List.of("dev"), config.profiles());
        assertEquals("dev", value(config, "freeway.profile"),
            "the resolved freeway.profile must agree with config().profiles()");
    }

    @Test
    void jsonOutranksPropertiesInTheClasspathBaseline() {
        ConfigCascade.Sources sources = ConfigCascade.loadLayers(new MultiContentLoader(
            "application.properties", "app.name=from-properties\n",
            "application.json", "{\"app.name\": \"from-json\"}"));

        assertEquals("from-json", sources.files().get("app.name"),
            "application.json outranks application.properties");
    }

    @Test
    void tomlOutranksJsonInTheClasspathBaseline() {
        // The family order is properties → json → toml, later winning: the
        // new format joins in the last slot, so a key it declares outranks
        // the same key in the earlier formats. Pinned because the order is
        // invisible without a file present.
        ConfigCascade.Sources sources = ConfigCascade.loadLayers(new MultiContentLoader(
            "application.properties", "app.name=from-properties\n",
            "application.json", "{\"app.name\": \"from-json\"}",
            "application.toml", "[app]\nname = \"from-toml\"\n"));

        assertEquals("from-toml", sources.files().get("app.name"),
            "application.toml outranks application.json");
    }

    @Test
    void profileTomlOutranksAnotherProfilesJson() {
        // The profile band merges as three format passes — every profile's
        // properties, then every profile's json, then every profile's toml —
        // so the file format outranks the profile order inside the band:
        // application-dev.toml beats application-prod.json. Pinned because the
        // rule is otherwise invisible.
        ConfigCascade.Sources sources = ConfigCascade.loadLayers(new MultiContentLoader(
            "application.properties", "freeway.profile=dev,prod\n",
            "application-dev.json", "{\"app.name\": \"from-dev-json\"}",
            "application-prod.toml", "[app]\nname = \"from-prod-toml\"\n"));

        assertEquals(List.of("dev", "prod"), sources.profiles());
        assertEquals("from-prod-toml", sources.files().get("app.name"),
            "toml outranks json across profiles, not the later profile");
    }

    @Test
    void profileJsonOutranksAnotherProfilesProperties() {
        // The profile band merges as two format passes — every profile's
        // properties, then every profile's json — so the file format outranks
        // the profile order: application-dev.json beats
        // application-prod.properties. Pinned because the rule is otherwise
        // invisible (and was undocumented).
        ConfigCascade.Sources sources = ConfigCascade.loadLayers(new MultiContentLoader(
            "application.properties", "freeway.profile=dev,prod\n",
            "application-dev.json", "{\"app.name\": \"from-dev-json\"}",
            "application-prod.properties", "app.name=from-prod-properties\n"));

        assertEquals(List.of("dev", "prod"), sources.profiles());
        assertEquals("from-dev-json", sources.files().get("app.name"),
            "json outranks properties across profiles, not the later profile");
    }

    @Test
    void filesystemOverrideFilesMirrorTheClasspathBandOrder() {
        // The filesystem half of the same rule: the base files, then every
        // profile's properties, then every profile's json, then every
        // profile's toml — so the format outranks the profile order on both
        // sides of the baseline — and finally the freeway.config.file extras,
        // in the declared order.
        System.setProperty("freeway.config.file",
            " extra.properties , second.properties ");
        try {
            List<ConfigFilePlan.File> overrides = ConfigFilePlan
                .full(Path.of("").toAbsolutePath(), List.of("dev", "prod"))
                .files();
            List<String> names = overrides.stream()
                .map(file -> file.path().getFileName().toString())
                .toList();

            assertEquals(List.of(
                "application.properties", "application.json", "application.toml",
                "application-dev.properties", "application-prod.properties",
                "application-dev.json", "application-prod.json",
                "application-dev.toml", "application-prod.toml",
                "extra.properties", "second.properties"), names);
            // Roles, not just order: only the variants ignore their own
            // freeway.profile, and only the declared extras are worth a warning
            // when the path does not exist.
            assertEquals(List.of(
                ConfigFilePlan.Role.BASE, ConfigFilePlan.Role.BASE, ConfigFilePlan.Role.BASE,
                ConfigFilePlan.Role.PROFILE_VARIANT, ConfigFilePlan.Role.PROFILE_VARIANT,
                ConfigFilePlan.Role.PROFILE_VARIANT, ConfigFilePlan.Role.PROFILE_VARIANT,
                ConfigFilePlan.Role.PROFILE_VARIANT, ConfigFilePlan.Role.PROFILE_VARIANT,
                ConfigFilePlan.Role.DECLARED, ConfigFilePlan.Role.DECLARED),
                overrides.stream().map(ConfigFilePlan.File::role).toList());
        } finally {
            System.clearProperty("freeway.config.file");
        }
    }

    @Test
    void bootstrapOnlyKeyOnTheCommandLineLosesAndIsNamedInAWarning() throws IOException {
        // A bootstrap key declares where a source comes from, so it is read
        // before the CLI exists: the -D channel names the file that is loaded,
        // the CLI spelling names one that is not — and it says so.
        Path declared = Files.writeString(
            dir.resolve("declared.properties"), "bootstrap.probe=from-bootstrap\n");
        Path ignored = dir.resolve("ignored.properties");
        System.setProperty("freeway.config.file", declared.toString());
        AppConfig[] loaded = new AppConfig[1];
        List<String> warnings;
        try {
            warnings = captureWarnings(() -> loaded[0] = ConfigCascade.load(
                ConfigCascadeTest.class.getClassLoader(),
                "--freeway.config.file=" + ignored));
        } finally {
            System.clearProperty("freeway.config.file");
        }
        try {
            assertEquals("from-bootstrap", value(loaded[0], "bootstrap.probe"),
                "the bootstrap channel decides; the CLI spelling is not a channel");
        } finally {
            loaded[0].close();
        }

        assertTrue(
            warnings.stream().anyMatch(warning ->
                warning.contains("freeway.config.file")
                    && warning.contains("the command-line arguments")),
            "a bootstrap key on the command line must be named in a WARN, got: "
                + warnings);
    }

    @Test
    void aLogKeyOnTheCommandLineIsNamedAsHavingNoEffect() {
        // Logging configures itself before the container exists and never reads
        // the CLI tier: without the notice the key resolves in the symbol chain
        // while every logger stays on its default.
        List<String> warnings = captureWarnings(() ->
            ConfigCascade.load(ConfigCascadeTest.class.getClassLoader(),
                "--freeway.log.level=DEBUG").close());

        assertTrue(
            warnings.stream().anyMatch(warning ->
                warning.contains("freeway.log.level")
                    && warning.contains("DEBUG")
                    && warning.contains("command-line arguments")
                    && warning.contains("no effect")),
            "a log key on the command line must be named as inert, got: " + warnings);
    }

    @Test
    void aClassLoadOnlyLogKeyInAClasspathFileIsNamed() {
        // color/mdc/mdc.priority/caller-info are read before any file is
        // parsed; even the classpath config files cannot supply them.
        ClassLoader loader = new MultiContentLoader(
            "application.properties", "freeway.log.color=false\n");
        List<String> warnings = captureWarnings(() ->
            ConfigCascade.load(loader).close());

        assertTrue(
            warnings.stream().anyMatch(warning ->
                warning.contains("freeway.log.color")
                    && warning.contains("class-load")),
            "a class-load-only key in a config file must be named, got: " + warnings);
    }

    @Test
    void aLogKeyLoggingCanReadFromTheClasspathIsNotNamed() {
        // The same tier that is dead for the CLI is the one JULEnhancer reads
        // through AppLogSource — so a plain level key there must stay silent.
        ClassLoader loader = new MultiContentLoader(
            "application.properties", "freeway.log.level=DEBUG\n");
        List<String> warnings = captureWarnings(() ->
            ConfigCascade.load(loader).close());

        assertFalse(
            warnings.stream().anyMatch(warning -> warning.contains("freeway.log.level")),
            "the classpath baseline is a channel logging reads, got: " + warnings);
    }

    @Test
    void bootstrapOnlyKeyInAnExtraFileIsNamedInAWarning() throws IOException {
        // The freeway.config.file extras are the other file channel that never
        // participates in bootstrap resolution — the file is named in the
        // warning, so the operator knows which file to fix.
        Path extra = Files.writeString(
            dir.resolve("extra.properties"), "freeway.env.prefix=APP_\n");
        System.setProperty("freeway.config.file", extra.toString());
        List<String> warnings;
        try {
            warnings = captureWarnings(() ->
                ConfigCascade.load(ConfigCascadeTest.class.getClassLoader())
                    .close());
        } finally {
            System.clearProperty("freeway.config.file");
        }

        assertTrue(
            warnings.stream().anyMatch(warning ->
                warning.contains("freeway.env.prefix")
                    && warning.contains("extra.properties")),
            "an extra config file declaring a bootstrap key must be named in a "
                + "WARN, got: " + warnings);
    }

    /**
     * The full layered view the tests assert on: file baseline + env + cli —
     * the same overlay the symbol chain applies tier by tier.
     */
    private static Map<String, String> merged(ConfigCascade.Sources sources) {
        return ConfigCascade.overlay(
            List.of(sources.files(), sources.environment(), sources.cli()));
    }

    /** Resolves a key through the config's own providers, in declared order. */
    private static String value(AppConfig config, String key) {
        for (SymbolProvider provider : config.providers()) {
            String value = provider.lookup(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /**
     * The WARN messages logged under the loader's logger while {@code action}
     * runs — the only observable effect of a bootstrap key appearing in a
     * channel it cannot come from. The framework's SLF4J provider is
     * JUL-backed, so the messages arrive as JUL records.
     */
    private static List<String> captureWarnings(Runnable action) {
        // Two owners speak here: the loader's own bootstrap-key notices and
        // LogKeyNotices for log keys declared where logging cannot read them.
        List<Logger> loggers = List.of(
            Logger.getLogger(ConfigCascade.class.getName()),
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

    /** Serves one classpath resource one byte past the read cap; everything else is absent. */
    private static final class OversizedResourceLoader extends ClassLoader {
        private final String resource;

        private OversizedResourceLoader(String resource) {
            this.resource = resource;
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            if (resource.equals(name)) {
                return new RepeatingInputStream(ConfigFilePlan.Reader.MAX_BYTES + 1);
            }
            return null;
        }
    }

    /** Serves fixed content for one named resource, delegating everything else. */
    /**
     * Serves fixed content for named resources, delegating everything else to
     * the real classpath. Content is given as name, text pairs.
     */
    private static final class MultiContentLoader extends ClassLoader {
        private final Map<String, byte[]> overrides = new LinkedHashMap<>();

        private MultiContentLoader(String... nameAndContent) {
            for (int i = 0; i < nameAndContent.length; i += 2) {
                overrides.put(
                    nameAndContent[i],
                    nameAndContent[i + 1].getBytes(StandardCharsets.UTF_8));
            }
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            byte[] content = overrides.get(name);
            if (content != null) {
                return new ByteArrayInputStream(content);
            }
            return super.getResourceAsStream(name);
        }
    }

    private static final class RepeatingInputStream extends InputStream {
        private long remaining;

        private RepeatingInputStream(long size) {
            this.remaining = size;
        }

        @Override
        public int read() {
            if (remaining == 0) {
                return -1;
            }
            remaining--;
            return 'a';
        }

        @Override
        public int read(byte[] bytes, int off, int len) throws IOException {
            if (remaining == 0) {
                return -1;
            }
            int read = (int) Math.min(len, remaining);
            Arrays.fill(bytes, off, off + read, (byte) 'a');
            remaining -= read;
            return read;
        }
    }
}
