package com.jujin.freeway.commons.coercion;

import java.io.File;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Date;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static java.util.Map.entry;

public final class CoercerDefault implements Coercer {

    private final ConcurrentHashMap<CoercionKey, CoerceRule<?, ?>> rules =
        new ConcurrentHashMap<>();

    /** Rules indexed by target type for assignable-source lookups in {@link #supports}. */
    private final Map<Class<?>, List<CoerceRule<?, ?>>> rulesByTarget =
        new ConcurrentHashMap<>();

    /** Serializes the paired updates of {@link #rules} and {@link #rulesByTarget}. */
    private final Object rulesLock = new Object();

    private static final Map<Class<?>, Object> PRIMITIVE_DEFAULTS = Map.of(
            boolean.class, Boolean.FALSE,
        char.class,     '\0',
        byte.class,         (byte) 0,
        short.class,        (short) 0,
        int.class,      0,
        long.class,     0L,
        float.class,    0f,
        double.class,   0d
    );

    public CoercerDefault register(CoerceRule<?, ?> rule) {
        if (rule == null) {
            throw new IllegalArgumentException("CoerceRule must not be null");
        }
        CoercionKey key = new CoercionKey(rule.sourceType(), rule.targetType());
        synchronized (rulesLock) {
            CoerceRule<?, ?> previous = rules.put(key, rule);
            List<CoerceRule<?, ?>> index = rulesByTarget
                .computeIfAbsent(rule.targetType(), k -> new CopyOnWriteArrayList<>());
            if (previous != null) {
                // Re-registration replaces rather than stacks, so the assignable-
                // source index cannot accumulate stale duplicates. Remove-then-add
                // also covers previous == rule (same instance registered twice).
                // CoerceRule equality compares (source, target, mapping); within
                // one target list only source differs, so removal cannot touch a
                // different key's rule.
                index.remove(previous);
            }
            index.add(rule);
        }
        return this;
    }

    /**
     * Registers the rule only when no exact rule exists for the same
     * (source, target) pair — caller-registered rules keep priority.
     */
    public CoercerDefault registerIfAbsent(CoerceRule<?, ?> rule) {
        if (rule == null) {
            throw new IllegalArgumentException("CoerceRule must not be null");
        }
        CoercionKey key = new CoercionKey(rule.sourceType(), rule.targetType());
        synchronized (rulesLock) {
            // The lock makes the key map and the assignable-source index one
            // update: a racing register for the same key cannot publish a
            // replacement while this rule is still being inserted into the
            // index (which used to leave the stale rule selectable for
            // subtype sources).
            if (rules.putIfAbsent(key, rule) != null) {
                return this;
            }
            rulesByTarget
                .computeIfAbsent(rule.targetType(), k -> new CopyOnWriteArrayList<>())
                .add(rule);
        }
        return this;
    }

    public void clearRules() {
        synchronized (rulesLock) {
            rules.clear();
            rulesByTarget.clear();
        }
    }

    // --- static utilities ---

    public static Object defaultValue(Class<?> type) {
        if (type == null || !type.isPrimitive()) {
            return null;
        }
        return PRIMITIVE_DEFAULTS.get(type);
    }

    public static Class<?> box(Class<?> type) {
        if (type == null || !type.isPrimitive()) {
            return type;
        }
        return BOXED_TYPES.get(type);
    }

    // --- supports / conversions ---

    @Override
    public boolean supports(Class<?> sourceType, Class<?> targetType) {
        Objects.requireNonNull(sourceType, "sourceType");
        Objects.requireNonNull(targetType, "targetType");

        if (rules.containsKey(new CoercionKey(sourceType, targetType))) {
            return true;
        }
        if (findAssignableRule(sourceType, targetType) != null) {
            return true;
        }
        return supportsBuiltin(sourceType, targetType);
    }

    @Override
    public Map<Class<?>, Set<Class<?>>> conversions() {
        Map<Class<?>, Set<Class<?>>> map = new LinkedHashMap<>();

        for (CoerceRule<?, ?> rule : rules.values()) {
            map.computeIfAbsent(rule.targetType(), k ->
                new LinkedHashSet<>()
            ).add(rule.sourceType());
        }

        for (Class<?> target : BUILTIN_COERCERS.keySet()) {
            map.computeIfAbsent(target, k -> new LinkedHashSet<>()).add(
                Object.class
            );
        }

        return Map.copyOf(map);
    }

    private static boolean supportsBuiltin(
        Class<?> sourceType,
        Class<?> targetType
    ) {
        if (sourceType == Void.class) return true;
        if (targetType.isAssignableFrom(sourceType)) return true;
        return (
            BUILTIN_COERCERS.containsKey(box(targetType)) || targetType.isEnum()
        );
    }

    // ==================================================================
    //  Built-in coercion dispatch
    // ==================================================================

    @FunctionalInterface
    private interface BuiltinCoercer {
        Object coerce(Object value);
    }

    private static final Map<Class<?>, BuiltinCoercer> BUILTIN_COERCERS =
        Map.ofEntries(
            // -- identity / string --
            entry(String.class, v -> String.valueOf(v)),

            // -- boolean --
            entry(Boolean.class, CoercerDefault::coerceToBoolean),
            entry(boolean.class, CoercerDefault::coerceToBoolean),

            // -- character --
            entry(Character.class, CoercerDefault::coerceToCharacter),
            entry(char.class, CoercerDefault::coerceToCharacter),

            // -- integral numbers --
            entry(Integer.class, v -> coerceNumber(v, Integer.class)),
            entry(int.class, v -> coerceNumber(v, Integer.class)),
            entry(Long.class, v -> coerceNumber(v, Long.class)),
            entry(long.class, v -> coerceNumber(v, Long.class)),
            entry(Short.class, v -> coerceNumber(v, Short.class)),
            entry(short.class, v -> coerceNumber(v, Short.class)),
            entry(Byte.class, v -> coerceNumber(v, Byte.class)),
            entry(byte.class, v -> coerceNumber(v, Byte.class)),

            // -- floating-point --
            entry(Double.class, v -> coerceNumber(v, Double.class)),
            entry(double.class, v -> coerceNumber(v, Double.class)),
            entry(Float.class, v -> coerceNumber(v, Float.class)),
            entry(float.class, v -> coerceNumber(v, Float.class)),

            // -- decimal --
            entry(BigDecimal.class, CoercerDefault::coerceToBigDecimal),
            entry(BigInteger.class, CoercerDefault::coerceToBigInteger),

            // -- temporal --
            entry(LocalDate.class, v -> LocalDate.parse(String.valueOf(v))),
            entry(LocalTime.class, v -> LocalTime.parse(String.valueOf(v))),
            entry(LocalDateTime.class, v ->
                LocalDateTime.parse(String.valueOf(v))
            ),
            entry(OffsetTime.class, v -> OffsetTime.parse(String.valueOf(v))),
            entry(OffsetDateTime.class, v ->
                OffsetDateTime.parse(String.valueOf(v))
            ),
            entry(ZonedDateTime.class, v ->
                ZonedDateTime.parse(String.valueOf(v))
            ),
            entry(Instant.class, v -> Instant.parse(String.valueOf(v))),
            entry(Date.class, v -> Date.from(Instant.parse(String.valueOf(v)))),

            // -- uuid --
            entry(UUID.class, v -> UUID.fromString(String.valueOf(v))),

            // -- uri / url / path / locale --
            entry(URI.class, v -> URI.create(String.valueOf(v))),
            entry(URL.class, CoercerDefault::coerceToURL),
            entry(Path.class, v -> Paths.get(String.valueOf(v))),
            entry(File.class, v -> new File(String.valueOf(v))),
            entry(Locale.class, v -> Locale.forLanguageTag(String.valueOf(v))),

            // -- optional primitives --
            entry(OptionalInt.class, v -> OptionalInt.of(
                coerceNumber(v, Integer.class).intValue()
            )),
            entry(OptionalLong.class, v -> OptionalLong.of(
                coerceNumber(v, Long.class).longValue()
            )),
            entry(OptionalDouble.class, v -> OptionalDouble.of(
                coerceNumber(v, Double.class).doubleValue()
            )),
            entry(Optional.class, v -> Optional.of(v)),

            // -- duration --
            entry(Duration.class, CoercerDefault::coerceToDuration)
        );

    private static URL coerceToURL(Object value) {
        try { return URI.create(String.valueOf(value)).toURL(); }
        catch (Exception e) { throw new IllegalArgumentException("Cannot coerce to URL: " + value, e); }
    }

    @SuppressWarnings("unchecked")
    private static <T> T coerceInternal(Object value, Class<T> targetType) {
        if (value == null) {
            if (targetType == OptionalInt.class) return (T) OptionalInt.empty();
            if (targetType == OptionalLong.class) return (T) OptionalLong.empty();
            if (targetType == OptionalDouble.class) return (T) OptionalDouble.empty();
            if (targetType == Optional.class) return (T) Optional.empty();
            return (T) defaultValue(targetType);
        }
        if (targetType.isInstance(value)) {
            return targetType.cast(value);
        }
        BuiltinCoercer c = BUILTIN_COERCERS.get(box(targetType));
        if (c != null) {
            return (T) c.coerce(value);
        }
        if (targetType.isEnum()) {
            return (T) coerceToEnum(value, targetType);
        }
        throw new IllegalArgumentException(
            "Unsupported coercion to " + targetType.getName()
        );
    }

    // ==================================================================
    //  Per-type coercion methods (called from BUILTIN_COERCERS)
    // ==================================================================

    private static Boolean coerceToBoolean(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return isTruthyNumber(n);
        String text = String.valueOf(value).trim();
        if (
            "true".equalsIgnoreCase(text) ||
            "yes".equalsIgnoreCase(text) ||
            "on".equalsIgnoreCase(text) ||
            "1".equals(text)
        ) {
            return true;
        }
        if (
            "false".equalsIgnoreCase(text) ||
            "no".equalsIgnoreCase(text) ||
            "off".equalsIgnoreCase(text) ||
            "0".equals(text)
        ) {
            return false;
        }
        throw new IllegalArgumentException(
            "Unrecognized boolean value: " + value
        );
    }

    /**
     * Non-zero test for numeric sources. {@code intValue() != 0} truncates to
     * {@code int} first, so {@code 0.5} and {@code 4294967296L} (2^32) both
     * answered {@code false} — the very corruption the integral path forbids
     * (see {@link #coerceNumber}). The magnitude is compared exactly instead.
     * The two non-finite sources keep their documented answers: NaN is falsy,
     * and an infinite magnitude is truthy (it saturates, never reaching zero).
     */
    private static boolean isTruthyNumber(Number n) {
        if (n instanceof Double d) {
            if (d.isNaN()) return false;
            if (d.isInfinite()) return true;
        }
        if (n instanceof Float f) {
            if (f.isNaN()) return false;
            if (f.isInfinite()) return true;
        }
        return coerceToBigDecimal(n).signum() != 0;
    }

    private static Character coerceToCharacter(Object value) {
        if (value instanceof Number n) {
            // Numeric sources follow the Java (char) cast semantics — code
            // point, not the decimal string's first character. 65 → 'A',
            // and out-of-range values fail loudly instead of truncating.
            rejectNonFinite(n, "Character");
            // longValue() narrows BigInteger/BigDecimal to the low 64 bits,
            // so the range check must run on the exact value first.
            BigInteger bi;
            if (n instanceof BigDecimal bd) {
                requireIntegralMagnitude(bd, "Character");
                bi = bd.toBigInteger(); // truncate the fraction, like (char)
            } else if (n instanceof BigInteger i) {
                bi = i;
            } else {
                bi = BigInteger.valueOf(n.longValue());
            }
            if (
                bi.compareTo(BigInteger.ZERO) < 0 ||
                bi.compareTo(BigInteger.valueOf(Character.MAX_VALUE)) > 0
            ) {
                throw new IllegalArgumentException(
                    "Cannot coerce " + n + " to Character: out of range 0.."
                        + (int) Character.MAX_VALUE
                );
            }
            return (char) bi.intValue();
        }
        String text = String.valueOf(value);
        return text.isEmpty() ? '\0' : text.charAt(0);
    }

    private static BigDecimal coerceToBigDecimal(Object value) {
        if (value instanceof BigDecimal d) return d;
        if (value instanceof BigInteger i) return new BigDecimal(i);
        if (value instanceof Number n) return new BigDecimal(String.valueOf(n));
        String text = String.valueOf(value).strip();
        requireExactNumberLength(text, "BigDecimal");
        return new BigDecimal(text);
    }

    private static BigInteger coerceToBigInteger(Object value) {
        if (value instanceof BigInteger i) return i;
        if (value instanceof BigDecimal d) {
            requireIntegralMagnitude(d, "BigInteger");
            return d.toBigInteger();
        }
        if (value instanceof Number n) {
            rejectNonFinite(n, "BigInteger");
            // Route through the decimal representation: longValue() would
            // silently saturate out-of-range floats (1e30 → Long.MAX_VALUE).
            BigDecimal decimal = new BigDecimal(String.valueOf(n));
            requireIntegralMagnitude(decimal, "BigInteger");
            return decimal.toBigInteger();
        }
        String text = String.valueOf(value).strip();
        requireExactNumberLength(text, "BigInteger");
        try {
            return new BigInteger(text);
        } catch (NumberFormatException e) {
            // Decimal or exponent notation ("1e30", "5.5") — the BigInteger
            // constructor rejects it; route through BigDecimal like the
            // Number path so the magnitudes match.
            BigDecimal decimal = new BigDecimal(text);
            requireIntegralMagnitude(decimal, "BigInteger");
            return decimal.toBigInteger();
        }
    }

    /**
     * Bounds the integral magnitude before {@code BigDecimal.toBigInteger()}
     * materializes it: a short exponent spelling such as {@code 1e999999999}
     * is cheap to parse and store but allocates a billion-digit BigInteger.
     * Integral digits are {@code precision - scale} (a negative scale makes a
     * huge exponent show up here), compared in long space so the arithmetic
     * itself cannot overflow.
     */
    private static void requireIntegralMagnitude(BigDecimal value, String target) {
        long integralDigits = (long) value.precision() - value.scale();
        if (integralDigits > MAX_EXACT_NUMBER_LENGTH) {
            throw new IllegalArgumentException(
                "Cannot coerce to " + target + ": integral magnitude has too many digits");
        }
    }

    /**
     * Bounds arbitrary textual decimal parsing: BigInteger/BigDecimal parsing
     * is super-linear in digit count, so a huge string (for example from an
     * untrusted JSON string value) must fail fast instead of burning CPU.
     */
    private static final int MAX_EXACT_NUMBER_LENGTH = 1_000;

    private static void requireExactNumberLength(String text, String target) {
        if (text.length() > MAX_EXACT_NUMBER_LENGTH) {
            throw new IllegalArgumentException(
                "Cannot coerce to " + target + ": numeric text length "
                    + text.length() + " exceeds limit "
                    + MAX_EXACT_NUMBER_LENGTH);
        }
    }

    private static Duration coerceToDuration(Object value) {
        String text = String.valueOf(value).trim();
        // ISO-8601 first (e.g. "PT1H30M" from Duration.toString()) — multi-unit
        // values would otherwise be misread by the single-suffix branches below
        // (and "PT1H30M" ends with 'm', hitting Long.parseLong("PT1H30")).
        try {
            return Duration.parse(text);
        } catch (DateTimeParseException ignored) {
            // fall through to the legacy single-suffix / raw-millis forms
        }
        if (text.endsWith("ms")) return Duration.ofMillis(
            Long.parseLong(text.substring(0, text.length() - 2).trim())
        );
        if (text.endsWith("s")) return Duration.ofSeconds(
            Long.parseLong(text.substring(0, text.length() - 1).trim())
        );
        if (text.endsWith("m")) return Duration.ofMinutes(
            Long.parseLong(text.substring(0, text.length() - 1).trim())
        );
        if (text.endsWith("h")) return Duration.ofHours(
            Long.parseLong(text.substring(0, text.length() - 1).trim())
        );
        return Duration.ofMillis(Long.parseLong(text));
    }

    @SuppressWarnings("unchecked")
    private static <T extends Enum<T>> T coerceToEnum(
        Object value,
        Class<?> targetType
    ) {
        Class<T> enumType = (Class<T>) targetType.asSubclass(Enum.class);
        String name = String.valueOf(value);
        try {
            return Enum.valueOf(enumType, name);
        } catch (IllegalArgumentException e) {
            for (T constant : enumType.getEnumConstants()) {
                if (constant.name().equalsIgnoreCase(name)) {
                    return constant;
                }
            }
            throw e;
        }
    }

    // ==================================================================
    //  Number coercion
    // ==================================================================

    private static Number coerceNumber(Object value, Class<?> targetType) {
        if (value instanceof Number n) {
            return coerceNumberFromNumber(n, targetType);
        }
        return coerceNumberFromString(String.valueOf(value), targetType);
    }

    private static Number coerceNumberFromNumber(
        Number n,
        Class<?> targetType
    ) {
        // Guard against NaN/Infinity for targets that cannot represent them.
        if (targetType != Double.class && targetType != Float.class) {
            rejectNonFinite(n, targetType.getSimpleName());
            // Guard against overflow for integral targets — every source type,
            // not just BigInteger/BigDecimal. Long/Double/Float sources silently
            // wrap via intValue()/shortValue()/byteValue(), corrupting data
            // (e.g. 3_000_000_000L → int must fail loudly, not become -1294967296).
            // Compare the truncated integer before narrowing to the target.
            checkRange(exactIntegerValue(n), targetType);
        }
        Function<Number, ? extends Number> narrower = NARROWERS.get(targetType);
        // Exhaustive over the boxed numeric targets routed here by
        // BUILTIN_COERCERS; a new target must extend the NARROWERS map.
        if (narrower == null) {
            throw new IllegalStateException(
                "Unhandled numeric target type: " + targetType);
        }
        return narrower.apply(n);
    }

    /** Truncated integer magnitude, before narrowing can wrap or saturate it. */
    private static BigInteger exactIntegerValue(Number n) {
        if (n instanceof BigInteger i) return i;
        if (n instanceof BigDecimal d) {
            requireIntegralMagnitude(d, "integral");
            return d.toBigInteger();
        }
        // A floating-point value can be exactly representable even when its
        // shortest decimal spelling rounds beyond an integral boundary.
        BigDecimal decimal = n instanceof Float || n instanceof Double
            ? new BigDecimal(n.doubleValue())
            : new BigDecimal(String.valueOf(n));
        requireIntegralMagnitude(decimal, "integral");
        return decimal.toBigInteger();
    }

    /**
     * Rejects NaN/Infinite floating-point sources for targets that cannot
     * represent them. {@code target} is used verbatim in the error message.
     */
    private static void rejectNonFinite(Number n, String target) {
        if (
            (n instanceof Double d && (d.isNaN() || d.isInfinite())) ||
            (n instanceof Float f && (f.isNaN() || f.isInfinite()))
        ) {
            throw new IllegalArgumentException(
                "Cannot coerce " + n + " to " + target
            );
        }
    }

    /** Number→Number narrowing per boxed numeric target — the single
     *  definition shared by the Number-source path and the BigDecimal
     *  fallback of the string path. Double/Float reject an Infinity result
     *  (a non-float source such as 1e400 would overflow to Infinity). */
    private static final Map<Class<?>, Function<Number, ? extends Number>> NARROWERS =
        Map.of(
            Integer.class, Number::intValue,
            Long.class,    Number::longValue,
            Short.class,   Number::shortValue,
            Byte.class,    Number::byteValue,
            Double.class,  CoercerDefault::narrowDouble,
            Float.class,   CoercerDefault::narrowFloat
        );

    private static Double narrowDouble(Number n) {
        if (n instanceof Double d) return d;
        double d = n.doubleValue();
        if (Double.isInfinite(d) && !isNonFiniteSource(n)) {
            throw new IllegalArgumentException(
                "Cannot coerce " + n + " to Double: out of range"
            );
        }
        return d;
    }

    private static Float narrowFloat(Number n) {
        if (n instanceof Float f) return f;
        float f = n.floatValue();
        if (Float.isInfinite(f) && !isNonFiniteSource(n)) {
            throw new IllegalArgumentException(
                "Cannot coerce " + n + " to Float: out of range"
            );
        }
        return f;
    }

    private static boolean isNonFiniteSource(Number n) {
        return (n instanceof Double d && (d.isNaN() || d.isInfinite()))
            || (n instanceof Float f && (f.isNaN() || f.isInfinite()));
    }

    /** Range checks only ever see boxed targets — BUILTIN_COERCERS routes
     *  the primitive spellings to the same boxed keys. */
    private static void checkRange(BigInteger bi, long min, long max, String typeName) {
        if (bi.compareTo(BigInteger.valueOf(max)) > 0
                || bi.compareTo(BigInteger.valueOf(min)) < 0)
            throw new IllegalArgumentException("Cannot coerce " + bi + " to " + typeName);
    }

    private static void checkRange(BigInteger bi, Class<?> targetType) {
        if (targetType == Integer.class) {
            checkRange(bi, Integer.MIN_VALUE, Integer.MAX_VALUE, "Integer");
        } else if (targetType == Long.class) {
            checkRange(bi, Long.MIN_VALUE, Long.MAX_VALUE, "Long");
        } else if (targetType == Short.class) {
            checkRange(bi, Short.MIN_VALUE, Short.MAX_VALUE, "Short");
        } else if (targetType == Byte.class) {
            checkRange(bi, Byte.MIN_VALUE, Byte.MAX_VALUE, "Byte");
        }
    }

    private static void checkRange(BigDecimal bd, Class<?> targetType) {
        requireIntegralMagnitude(bd, targetType.getSimpleName());
        checkRange(bd.toBigInteger(), targetType);
    }

    private static Number coerceNumberFromString(
        String text,
        Class<?> targetType
    ) {
        // Trim like the Boolean/Duration paths do — " 12 " is a number.
        text = text.strip();
        if (
            targetType == Integer.class ||
            targetType == Long.class ||
            targetType == Short.class ||
            targetType == Byte.class
        ) {
            return parseIntegral(text, targetType);
        }
        if (targetType == Double.class) {
            return parseFiniteDouble(text);
        }
        if (targetType == Float.class) {
            return parseFiniteFloat(text);
        }
        // Exhaustive over the boxed numeric targets routed here by
        // BUILTIN_COERCERS; a new target must extend the chain above.
        throw new IllegalStateException("Unhandled numeric target type: " + targetType);
    }

    /**
     * Parses a finite double from {@code text}; NaN and Infinity are
     * rejected instead of returned.
     */
    private static double parseFiniteDouble(String text) {
        double d = Double.parseDouble(text);
        if (Double.isNaN(d)) {
            // "NaN" (any case) parses to NaN — reject it exactly like
            // Infinity so a config value can never silently become
            // Double.NaN (which later explodes in stringify or coerces
            // to false).
            throw new IllegalArgumentException(
                "Cannot coerce '" + text + "' to Double: not a finite number"
            );
        }
        if (Double.isInfinite(d)) {
            throw new IllegalArgumentException(
                "Cannot coerce '" + text + "' to Double: out of range"
            );
        }
        return d;
    }

    /**
     * Parses a finite float from {@code text}; NaN and Infinity are
     * rejected instead of returned.
     */
    private static float parseFiniteFloat(String text) {
        float f = Float.parseFloat(text);
        if (Float.isNaN(f)) {
            throw new IllegalArgumentException(
                "Cannot coerce '" + text + "' to Float: not a finite number"
            );
        }
        if (Float.isInfinite(f)) {
            throw new IllegalArgumentException(
                "Cannot coerce '" + text + "' to Float: out of range"
            );
        }
        return f;
    }

    /**
     * Parses an integral target from a string. Plain parse first; on a
     * {@link NumberFormatException} (decimal string or out-of-range literal)
     * route through {@link BigDecimal} with a range check so oversized values
     * fail loudly instead of wrapping, and fractional values truncate
     * consistently across all four integral targets.
     */
    private static Number parseIntegral(String text, Class<?> targetType) {
        try {
            if (targetType == Integer.class) return Integer.parseInt(text);
            if (targetType == Long.class) return Long.parseLong(text);
            if (targetType == Short.class) return Short.parseShort(text);
            return Byte.parseByte(text);
        } catch (NumberFormatException e) {
            requireExactNumberLength(text, targetType.getSimpleName());
            BigDecimal bd = new BigDecimal(text);
            checkRange(bd, targetType);
            return NARROWERS.get(targetType).apply(bd);
        }
    }

    // ==================================================================
    //  Constants
    // ==================================================================

    @Override
    @SuppressWarnings("unchecked")
    public <T> T coerce(Object input, Class<T> targetType) {
        if (targetType == null) {
            throw new IllegalArgumentException("targetType must not be null");
        }

        if (input == null) return coerceInternal(null, targetType);
        Class<?> sourceType = input.getClass();
        CoercionKey key = new CoercionKey(sourceType, targetType);

        CoerceRule<?, ?> rule = rules.get(key);
        // Fall back to rules whose source type is a supertype of the input
        // (e.g. a Number → String rule applies to Integer inputs), matching
        // what supports() already advertises. Null inputs keep their built-in
        // semantics and never trigger custom rules.
        if (rule == null) {
            rule = findAssignableRule(sourceType, targetType);
        }
        if (rule != null) {
            try {
                return (T) ((CoerceRule<Object, Object>) rule)
                    .mapping().apply(rule.sourceType().cast(input));
            } catch (Exception e) {
                throw new IllegalArgumentException(
                    String.format(
                        "Failed to coerce %s to %s using custom rule",
                        sourceType.getSimpleName(),
                        targetType.getSimpleName()
                    ),
                    e
                );
            }
        }

        try {
            return coerceInternal(input, targetType);
        } catch (Exception e) {
            throw new IllegalArgumentException(
                String.format(
                    "Failed to coerce %s to %s",
                    sourceType.getSimpleName(),
                    targetType.getSimpleName()
                ),
                e
            );
        }
    }

    /**
     * Finds the most specific custom rule whose source type is assignable
     * from the given input type. Ties keep insertion order.
     */
    private CoerceRule<?, ?> findAssignableRule(
        Class<?> sourceType,
        Class<?> targetType
    ) {
        List<CoerceRule<?, ?>> targetRules = rulesByTarget.get(targetType);
        if (targetRules == null) {
            return null;
        }
        CoerceRule<?, ?> best = null;
        for (CoerceRule<?, ?> rule : targetRules) {
            if (!rule.sourceType().isAssignableFrom(sourceType)) {
                continue;
            }
            if (best == null
                    || best.sourceType().isAssignableFrom(rule.sourceType())) {
                // rule's source type is more specific than the current best
                best = rule;
            }
        }
        return best;
    }

    private static final Map<Class<?>, Class<?>> BOXED_TYPES = Map.of(
        boolean.class,     Boolean.class,
        byte.class,        Byte.class,
        short.class,       Short.class,
        int.class,         Integer.class,
        long.class,        Long.class,
        float.class,       Float.class,
        double.class,      Double.class,
        char.class,        Character.class
    );

    private record CoercionKey(Class<?> sourceType, Class<?> targetType) {
        private CoercionKey {
            Objects.requireNonNull(sourceType, "sourceType");
            Objects.requireNonNull(targetType, "targetType");
        }
    }
}
