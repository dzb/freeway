package com.jujin.freeway.boot.conformance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Structural drift guards for the rules the module/package map relies on:
 * features do not depend on the cloud bundle, cross-module internal imports
 * stay absent, and public packages carry package documentation.
 */
class StructureConformanceTest {

    private static final Path REPO = findRepoRoot();
    private static final Pattern IMPORT = Pattern.compile(
        "^\\s*import\\s+(?:static\\s+)?([\\w.]+)\\s*;", Pattern.MULTILINE);
    private static final Map<String, String> MODULE_PACKAGES = Map.of(
        "freeway-commons", "com.jujin.freeway.commons",
        "freeway-ioc", "com.jujin.freeway.ioc",
        "freeway-boot", "com.jujin.freeway.boot",
        "freeway-http", "com.jujin.freeway.http",
        "freeway-db", "com.jujin.freeway.db",
        "freeway-flow", "com.jujin.freeway.flow",
        "freeway-cloud", "com.jujin.freeway.cloud");

    private static Path findRepoRoot() {
        Path candidate = Path.of("").toAbsolutePath().normalize();
        for (int depth = 0; depth < 6 && candidate != null; depth++) {
            if (Files.isRegularFile(candidate.resolve("AGENTS.md"))
                    && Files.isDirectory(candidate.resolve("freeway-boot"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        return null;
    }

    private static String slash(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static List<Path> mainSources() throws IOException {
        List<Path> result = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(REPO)) {
            walk.filter(Files::isRegularFile)
                .filter(p -> slash(p).endsWith(".java"))
                .filter(p -> slash(p).contains("/src/main/java/"))
                .filter(p -> !slash(p).contains("/target/"))
                .filter(p -> !slash(REPO.relativize(p)).startsWith(".")
                    && !slash(REPO.relativize(p)).contains("/."))
                .forEach(result::add);
        }
        return result;
    }

    @Test
    void cloudFeaturesDoNotImportTheCompositionBundle() throws IOException {
        assumeTrue(REPO != null, "repository layout not present");
        List<String> offenders = new ArrayList<>();
        for (Path file : mainSources()) {
            String path = slash(file);
            if (!path.contains("/freeway-cloud/src/main/java/com/jujin/freeway/cloud/")) {
                continue;
            }
            String feature = path.substring(
                path.indexOf("/freeway-cloud/src/main/java/com/jujin/freeway/cloud/")
                    + "/freeway-cloud/src/main/java/com/jujin/freeway/cloud/".length());
            if (!feature.contains("/")) {
                continue; // the bundle and root shared types may reference it
            }
            Matcher imports = IMPORT.matcher(Files.readString(file));
            while (imports.find()) {
                if (imports.group(1).equals("com.jujin.freeway.cloud.CloudModule")) {
                    offenders.add(REPO.relativize(file).toString());
                }
            }
        }
        assertEquals(List.of(), offenders,
            "a cloud feature must not depend on the composition bundle for vocabulary/identity");
    }

    @Test
    void noMainCodeImportsAnotherModulesInternalPackage() throws IOException {
        assumeTrue(REPO != null, "repository layout not present");
        List<String> offenders = new ArrayList<>();
        for (Path file : mainSources()) {
            String path = slash(file);
            String owner = MODULE_PACKAGES.entrySet().stream()
                .filter(entry -> path.contains("/" + entry.getKey() + "/src/main/java/"))
                .map(Map.Entry::getKey)
                .findFirst().orElse(null);
            if (owner == null) {
                continue;
            }
            Matcher imports = IMPORT.matcher(Files.readString(file));
            while (imports.find()) {
                String imported = imports.group(1);
                for (Map.Entry<String, String> entry : MODULE_PACKAGES.entrySet()) {
                    if (!entry.getKey().equals(owner)
                            && imported.startsWith(entry.getValue() + ".internal.")) {
                        offenders.add(REPO.relativize(file) + " -> " + imported);
                    }
                }
            }
        }
        assertEquals(List.of(), offenders,
            "cross-module internal imports must be replaced by a public contract");
    }

    @Test
    void cloudFeaturesDoNotReachIntoAnotherFeaturesInternalPackage() throws IOException {
        assumeTrue(REPO != null, "repository layout not present");
        List<String> offenders = new ArrayList<>();
        String prefix = "com.jujin.freeway.cloud.";
        for (Path file : mainSources()) {
            String path = slash(file);
            int index = path.indexOf("/freeway-cloud/src/main/java/com/jujin/freeway/cloud/");
            if (index < 0) {
                continue;
            }
            String featurePath = path.substring(index + "/freeway-cloud/src/main/java/com/jujin/freeway/cloud/".length());
            if (!featurePath.contains("/")) {
                continue;
            }
            String feature = featurePath.substring(0, featurePath.indexOf('/'));
            Matcher imports = IMPORT.matcher(Files.readString(file));
            while (imports.find()) {
                String imported = imports.group(1);
                if (!imported.startsWith(prefix)) {
                    continue;
                }
                String rest = imported.substring(prefix.length());
                int dot = rest.indexOf('.');
                if (dot < 0) {
                    continue;
                }
                String targetFeature = rest.substring(0, dot);
                if (!targetFeature.equals(feature) && rest.contains(".internal.")) {
                    offenders.add(REPO.relativize(file) + " -> " + imported);
                }
            }
        }
        assertEquals(List.of(), offenders,
            "a cloud feature must use another feature's public contract, not its internal package");
    }

    @Test
    void dbAndFlowKeepIoCInsideTheirModuleClass() throws IOException {
        assumeTrue(REPO != null, "repository layout not present");
        Map<String, String> allowed = Map.of(
            "freeway-db", "DbModule.java",
            "freeway-flow", "FlowModule.java");
        List<String> offenders = new ArrayList<>();
        for (Path file : mainSources()) {
            String path = slash(file);
            String module = allowed.keySet().stream()
                .filter(name -> path.contains("/" + name + "/src/main/java/"))
                .findFirst().orElse(null);
            if (module == null || file.getFileName().toString().equals(allowed.get(module))) {
                continue;
            }
            Matcher imports = IMPORT.matcher(Files.readString(file));
            while (imports.find()) {
                if (imports.group(1).startsWith("com.jujin.freeway.ioc.")) {
                    offenders.add(REPO.relativize(file) + " -> " + imports.group(1));
                }
            }
        }
        assertEquals(List.of(), offenders,
            "db/flow main code outside the module class must stay IoC-free");
    }

    @Test
    void everyMainPackageHasPackageInfo() throws IOException {
        assumeTrue(REPO != null, "repository layout not present");
        List<String> missing = new ArrayList<>();
        for (String module : MODULE_PACKAGES.keySet()) {
            Path root = REPO.resolve(module).resolve("src/main/java");
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(Files::isDirectory)
                    .filter(dir -> {
                        try (Stream<Path> files = Files.list(dir)) {
                            return files.anyMatch(p -> p.toString().endsWith(".java")
                                && !p.getFileName().toString().equals("package-info.java"));
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .filter(dir -> !Files.isRegularFile(dir.resolve("package-info.java")))
                    .forEach(dir -> missing.add(REPO.relativize(dir).toString()));
            }
        }
        assertTrue(missing.isEmpty(), "public source packages need package-info: " + missing);
    }
}
