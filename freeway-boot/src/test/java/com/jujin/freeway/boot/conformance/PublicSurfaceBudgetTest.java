package com.jujin.freeway.boot.conformance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Public top-level types in the stable core packages are an API budget too.
 * Cloud and the HTTP engine have their own budgets, and internal packages are
 * covered by {@code InternalSurfaceBudgetTest}; this file covers the rest.
 */
class PublicSurfaceBudgetTest {

    private static final Path REPO = findRepoRoot();
    private static final Path BUDGET = REPO == null ? null : REPO.resolve("api/public-surface.txt");
    private static final Pattern PUBLIC_TYPE = Pattern.compile(
        "(?m)^public\\s+(?:final\\s+|sealed\\s+|abstract\\s+|non-sealed\\s+)?"
            + "(?:class|interface|record|enum|@interface)\\s+([A-Za-z0-9_]+)");
    private static final Set<String> COVERED_MODULES = Set.of(
        "freeway-commons", "freeway-ioc", "freeway-boot", "freeway-http",
        "freeway-db", "freeway-flow");

    private static Path findRepoRoot() {
        Path candidate = Path.of("").toAbsolutePath().normalize();
        for (int depth = 0; depth < 6 && candidate != null; depth++) {
            if (Files.isRegularFile(candidate.resolve("api/public-surface.txt"))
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

    @Test
    void publicTypesInStablePackagesMatchTheBudget() throws IOException {
        assumeTrue(REPO != null && BUDGET != null, "repository layout not present");

        Set<String> expected = new LinkedHashSet<>();
        for (String line : Files.readAllLines(BUDGET)) {
            String entry = line.strip();
            if (!entry.isEmpty() && !entry.startsWith("#")) {
                expected.add(entry);
            }
        }

        Set<String> actual = new LinkedHashSet<>();
        try (Stream<Path> walk = Files.walk(REPO)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(p -> slash(p).endsWith(".java"))
                    .filter(p -> slash(p).contains("/src/main/java/"))
                    .filter(p -> !slash(p).contains("/internal/"))
                    .filter(p -> !slash(p).contains("/http/engine/"))
                    .filter(p -> !slash(p).contains("/target/"))
                    .filter(p -> !slash(REPO.relativize(p)).startsWith(".")
                        && !slash(REPO.relativize(p)).contains("/."))
                    .filter(p -> COVERED_MODULES.contains(
                        REPO.relativize(p).getName(0).toString()))
                    .toList()) {
                String relative = slash(REPO.relativize(file));
                Matcher matcher = PUBLIC_TYPE.matcher(Files.readString(file));
                while (matcher.find()) {
                    actual.add(relative + "#" + matcher.group(1));
                }
            }
        }

        assertEquals(expected, actual,
            "public API types are a budget: update api/public-surface.txt deliberately "
                + "when adding, removing or moving a public type");
    }
}
