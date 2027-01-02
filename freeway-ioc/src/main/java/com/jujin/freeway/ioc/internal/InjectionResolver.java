package com.jujin.freeway.ioc.internal;

import com.jujin.freeway.commons.bean.BeanIntrospector;
import com.jujin.freeway.commons.bean.BeanParameter;
import com.jujin.freeway.commons.bean.BeanPlan;
import com.jujin.freeway.commons.bean.BeanProperty;
import com.jujin.freeway.commons.coercion.Coercer;
import com.jujin.freeway.commons.util.Types;
import com.jujin.freeway.ioc.MissingBindingException;
import com.jujin.freeway.ioc.LoggerSource;
import com.jujin.freeway.ioc.Scope;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.AmbiguousBindingException;
import com.jujin.freeway.ioc.annotation.NotThreadSafe;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.ioc.extension.Extension;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

final class InjectionResolver {
    private static final Logger LOG = LoggerFactory.getLogger(InjectionResolver.class);

    private final ContainerImpl container;

    InjectionResolver(ContainerImpl container) {
        this.container = Objects.requireNonNull(container, "container");
    }

    /**
     * @param owner the binding being realized on the realize path; {@code null}
     *              for caller-owned instances from {@code Container.create},
     *              which have no binding and no knowable scope
     */
    Object[] resolveArguments(
        BindingImpl<?> owner, Class<?> ownerType, List<BeanParameter> parameters
    ) {
        Object[] args = new Object[parameters.size()];
        for (int i = 0; i < parameters.size(); i++) {
            try {
                args[i] = resolveParameter(owner, ownerType, parameters.get(i));
            } catch (MissingBindingException e) {
                // Parameter names need -parameters, which the build does not
                // enable — the index and declared type identify the point.
                throw requiredBy(
                    e,
                    "constructor parameter #" + (i + 1)
                        + " (" + parameters.get(i).type() + ")",
                    ownerType
                );
            }
        }
        return args;
    }

    /**
     * Re-wraps a missing binding with its injection point; nested
     * construction appends one level per frame:
     * {@code missing — point on inner — point on outer}.
     */
    private static MissingBindingException requiredBy(
        MissingBindingException e,
        String point,
        Class<?> ownerType
    ) {
        return new MissingBindingException(
            e.getMessage() + " — required by " + point + " on " + ownerType.getName(),
            e
        );
    }

    void injectFields(Object instance, BindingImpl<?> owner) {
        Class<?> ownerType = instance.getClass();
        rejectMethodParameterInjections(ownerType);
        rejectUnsupportedFieldInjections(ownerType);
        BeanPlan plan = BeanIntrospector.plan(ownerType);
        // A record's components are constructor parameters. Their annotations
        // also propagate to the final backing fields, which are read-only;
        // constructor injection has already resolved them, so field injection
        // must not mistake them for unsupported final fields.
        if (plan.record()) {
            return;
        }
        for (BeanProperty property : plan.properties()) {
            if (!property.isWritable()) {
                // A non-writable property (final field without setter, or a
                // getter-only computed value) carrying an injection annotation
                // would otherwise be silently skipped and keep its default
                // value until the error surfaces at runtime. Fail fast with a
                // clear directive instead. Non-writable properties WITHOUT any
                // injection annotation stay untouched (existing behavior).
                AnnotationLookup lookup = of(property);
                if (hasInjectionAnnotation(lookup) || hasSymbolAnnotation(lookup)) {
                    if (property.isFieldBacked()) {
                        throw new IllegalStateException(
                            "Cannot inject into final field " + property.name()
                                + " on " + ownerType.getName()
                                + " — use constructor injection instead"
                        );
                    }
                    throw new IllegalStateException(
                        "Cannot inject into non-writable property " + property.name()
                            + " on " + ownerType.getName()
                            + " — it is a getter-only derived value; annotate a "
                            + "writable field or use constructor injection instead"
                    );
                }
                continue;
            }
            Object value;
            try {
                value = resolveValue(
                    owner,
                    ownerType,
                    of(property),
                    property.type(),
                    Types.rawClass(property.type()),
                    false
                );
            } catch (MissingBindingException e) {
                throw requiredBy(e, "field '" + property.name() + "'", ownerType);
            }
            if (value == null) {
                continue;
            }
            try {
                property.write(instance, value);
            } catch (RuntimeException ex) {
                throw new RuntimeException(
                    "Unable to inject field " + property.name() + " on " + instance.getClass().getName(),
                    ex
                );
            }
        }
    }

    /**
     * Injection points on <em>method</em> parameters, which the container has
     * no way to satisfy: it resolves a type's constructor parameters and its
     * fields, and nothing else. A class-based proxy cannot stand in for a
     * concrete class here — the framework does no bytecode weaving — and
     * {@code MethodInvocation.args()} hands out a defensive copy, so an
     * advisor cannot substitute arguments either. The annotation still
     * <em>compiles</em>, because {@code PARAMETER} is in its target and is
     * required for the constructor parameters that do work. The parameter then
     * arrives exactly as the caller passed it, and a caller who expected the
     * container gets {@code null} and a later {@code NullPointerException}
     * that names neither the annotation nor the method.
     *
     * <p>So this fails instead, in the same spirit as the non-writable-field
     * check below: the annotation was written, the container cannot honor it,
     * and silence is the one outcome that leaves the reader with nothing to
     * act on. The failure lands at the first realization of the declaring
     * type, before its constructor runs — for a lazily realized singleton that
     * is the first {@code get()}, not boot; {@link Inject} says the same in
     * the annotation's own terms.
     */
    private static final ClassValue<List<String>> METHOD_PARAMETER_INJECTIONS =
        new ClassValue<>() {
            @Override
            protected List<String> computeValue(Class<?> type) {
                List<String> stray = new ArrayList<>();
                for (Class<?> c : scannedTypes(type)) {
                    for (Method method : c.getDeclaredMethods()) {
                        if (method.isSynthetic() || method.isBridge()) {
                            continue;
                        }
                        Annotation[][] parameters = method.getParameterAnnotations();
                        for (int i = 0; i < parameters.length; i++) {
                            for (Annotation annotation : parameters[i]) {
                                String name = annotation.annotationType().getSimpleName();
                                if (annotation instanceof Inject
                                        || annotation instanceof Symbol) {
                                    stray.add(c.getName() + "." + method.getName()
                                        + " parameter #" + (i + 1)
                                        + " carries @" + name);
                                }
                            }
                        }
                    }
                }
                return List.copyOf(stray);
            }
        };

    /**
     * The types whose declared methods are scanned: the class chain up to (but
     * excluding) {@code Object} and the JDK, plus every implemented interface,
     * transitively.
     *
     * <p>Interfaces are in the set because that is where the annotation is most
     * tempting — on an API method's parameter — and a method's annotations are
     * not inherited by its implementation, so a class-chain-only walk never
     * sees them and the promise that no such annotation goes unnoticed would be
     * false for the likeliest place to write one. Insertion order, so the
     * reported list is stable.
     */
    private static Set<Class<?>> scannedTypes(Class<?> type) {
        Set<Class<?>> types = new LinkedHashSet<>();
        for (Class<?> c = type;
             c != null && c != Object.class && !isJdkClass(c);
             c = c.getSuperclass()) {
            types.add(c);
            collectInterfaces(c, types);
        }
        return types;
    }

    private static void collectInterfaces(Class<?> type, Set<Class<?>> types) {
        for (Class<?> itf : type.getInterfaces()) {
            if (!isJdkClass(itf) && types.add(itf)) {
                collectInterfaces(itf, types);
            }
        }
    }

    /**
     * Static and transient fields are not bean properties, so the field plan
     * never visits them and the non-writable guard below cannot see an
     * injection annotation placed on one. Reject those declarations explicitly
     * instead of silently leaving the field unset.
     */
    private static final ClassValue<List<String>> UNSUPPORTED_FIELD_INJECTIONS =
        new ClassValue<>() {
            @Override
            protected List<String> computeValue(Class<?> type) {
                List<String> stray = new ArrayList<>();
                for (Class<?> c : scannedTypes(type)) {
                    for (Field field : c.getDeclaredFields()) {
                        if (field.isSynthetic()) {
                            continue;
                        }
                        boolean isStatic = Modifier.isStatic(field.getModifiers());
                        boolean isTransient = Modifier.isTransient(field.getModifiers());
                        if (!isStatic && !isTransient) {
                            continue;
                        }
                        String annotation = injectionAnnotationName(field);
                        if (annotation != null) {
                            stray.add(c.getName() + "." + field.getName()
                                + " is " + (isStatic ? "static" : "transient")
                                + " and carries @" + annotation);
                        }
                    }
                }
                return List.copyOf(stray);
            }
        };

    private static String injectionAnnotationName(Field field) {
        if (field.isAnnotationPresent(Inject.class)) {
            return "Inject";
        }
        if (field.isAnnotationPresent(Symbol.class)) {
            return "Symbol";
        }
        return null;
    }

    /**
     * Fails when {@code ownerType} carries an injection annotation on a static
     * or transient field — a field that neither the bean plan nor field
     * injection can write.
     */
    void rejectUnsupportedFieldInjections(Class<?> ownerType) {
        List<String> stray = UNSUPPORTED_FIELD_INJECTIONS.get(ownerType);
        if (stray.isEmpty()) {
            return;
        }
        throw new IllegalStateException(
            "Injection annotation on a static or transient field cannot be honored: "
                + String.join("; ", stray)
                + ". The container injects instance fields, not static or "
                + "transient fields; use a non-static, non-transient field or "
                + "constructor injection instead."
        );
    }

    /**
     * Fails when {@code ownerType} declares an injection annotation on a method
     * parameter. Called from {@link ContainerImpl#constructInstance} before the
     * constructor runs, and again from {@link #injectFields} — the second call
     * is a cache hit for a type that got past the first, and it covers an
     * instance that arrived from a provider already built.
     */
    void rejectMethodParameterInjections(Class<?> ownerType) {
        List<String> stray = METHOD_PARAMETER_INJECTIONS.get(ownerType);
        if (stray.isEmpty()) {
            return;
        }
        throw new IllegalStateException(
            "Injection annotation on a method parameter cannot be honored: "
                + String.join("; ", stray)
                + ". The container injects constructor parameters and fields, "
                + "and only those — it does not intercept calls to a concrete "
                + "class. Move the dependency to a constructor parameter or an "
                + "@Inject field, or take it as a plain parameter and let the "
                + "caller pass it."
        );
    }

    /**
     * The app-class boundary {@code BeanPlan.isJdkClass} applies when
     * collecting fields, copied rather than promoted: the predicate is three
     * lines and the two modules share no utility package, so promoting it would
     * add a public type to gain nothing. Keep the two in sync.
     *
     * <p>The boundary itself is not cosmetic — a superclass in the JDK cannot
     * be the user's declaration to fix, so reporting one would send the reader
     * after a file they do not own.
     */
    private static boolean isJdkClass(Class<?> type) {
        if (type.getClassLoader() == null) {
            return true;
        }
        String pkg = type.getPackageName();
        return pkg.startsWith("java.")
            || pkg.startsWith("javax.")
            || pkg.startsWith("jdk.");
    }

    private Object resolveParameter(
        BindingImpl<?> owner, Class<?> ownerType, BeanParameter parameter
    ) {
        Type parameterType = parameter.type();
        Class<?> rawType = Types.rawClass(parameterType);
        return resolveValue(owner, ownerType, of(parameter), parameterType, rawType, true);
    }

    /**
     * Resolves {@code List<Foo>}, {@code Map<String, Foo>} and their deferred
     * {@code Supplier<...>} forms from the contribution mechanism. Constructor
     * parameters consume contributions implicitly (the constructor is the
     * single mandatory injection point — failure is loud at startup, so there
     * is no silent-miss risk); fields require an explicit {@code @Inject}.
     *
     * <p>{@code List}/{@code Map} are complete-or-throw: the extension store
     * refuses the read while composition is still publishing that entry type.
     * {@code Supplier<List<Foo>>} is the lazy form for a consumer that must be
     * constructed during composition; the supplier is read after startup, when
     * the store is complete.
     *
     * <p>An explicit {@code @Inject("id")} on a {@code List}/{@code Map}/
     * {@code Supplier} injection point prefers a bound service with that id;
     * only when no such binding exists does resolution fall back to
     * contributions. This lets a user bind their own
     * {@code List<Foo>}/{@code Map<String, Foo>} service and inject it by id
     * instead of always receiving the contributed view.
     *
     * <p>{@code Extension<Foo>} is intentionally rejected — inject
     * {@code List<Foo>}, {@code Map<String, Foo>} or the deferred
     * {@code Supplier} form instead.
     */
    @SuppressWarnings("unchecked")
    private Object resolveContributed(
        BindingImpl<?> owner,
        Class<?> ownerType,
        Type memberType,
        Class<?> targetType,
        AnnotationLookup lookup,
        boolean parameterMode
    ) {
        if (!(memberType instanceof ParameterizedType pt)) {
            return null;
        }
        // A @Symbol on a List/Map injection point means "coerce the
        // configured value", not "consume contributions" — otherwise
        // @Symbol List<String> would silently inject an empty contribution
        // list and drop the configuration.
        if (hasSymbolAnnotation(lookup)) {
            return null;
        }
        // Constructor parameters consume contributions implicitly — the
        // constructor is the single mandatory injection point, so a
        // resolution failure is loud at startup and there is no
        // silent-miss risk. Fields require an explicit @Inject (they are
        // writable and can be forgotten). An explicit @Inject("id") on
        // either prefers a bound service of that type/id.
        if (!parameterMode && !hasInjectionAnnotation(lookup)) {
            return null;
        }
        Type[] typeArgs = pt.getActualTypeArguments();
        if (targetType == Extension.class) {
            throw new IllegalArgumentException(
                "Extension<V> is not injectable by design. "
                + "Use @Inject List<V> to consume all contributions, "
                + "or @Inject Map<String, V> to consume named contributions by id."
            );
        }
        if (targetType == List.class) {
            if (typeArgs.length < 1 || !(typeArgs[0] instanceof Class<?> entryType)) {
                return null;
            }
            Object bound = resolveById(owner, ownerType, targetType, lookup);
            if (bound != null) {
                return bound;
            }
            return contributedList(ownerType, entryType, parameterMode);
        }
        if (targetType == Map.class) {
            if (typeArgs.length < 2 || typeArgs[0] != String.class
                || !(typeArgs[1] instanceof Class<?> entryType)) {
                return null;
            }
            Object bound = resolveById(owner, ownerType, targetType, lookup);
            if (bound != null) {
                return bound;
            }
            return contributedMap(ownerType, entryType, parameterMode);
        }
        if (targetType == Supplier.class) {
            if (typeArgs.length != 1
                    || !(typeArgs[0] instanceof ParameterizedType nested)) {
                return null;
            }
            Class<?> nestedRaw = Types.rawClass(nested);
            Type[] nestedArgs = nested.getActualTypeArguments();
            if (nestedRaw == List.class) {
                if (nestedArgs.length < 1
                        || !(nestedArgs[0] instanceof Class<?> entryType)) {
                    return null;
                }
                Object bound = resolveById(owner, ownerType, targetType, lookup);
                if (bound != null) {
                    return bound;
                }
                return (Supplier<List<?>>) () ->
                    container.extension(entryType).all();
            }
            if (nestedRaw == Map.class) {
                if (nestedArgs.length < 2 || nestedArgs[0] != String.class
                        || !(nestedArgs[1] instanceof Class<?> entryType)) {
                    return null;
                }
                Object bound = resolveById(owner, ownerType, targetType, lookup);
                if (bound != null) {
                    return bound;
                }
                return (Supplier<Map<String, ?>>) () ->
                    container.extension(entryType).asMap();
            }
            return null;
        }
        return null;
    }

    private Object contributedList(
        Class<?> ownerType, Class<?> entryType, boolean parameterMode
    ) {
        try {
            return container.extension(entryType).all();
        } catch (IllegalStateException ex) {
            throw incomplete(ownerType, parameterMode,
                "List<" + entryType.getSimpleName() + ">", ex);
        }
    }

    private Object contributedMap(
        Class<?> ownerType, Class<?> entryType, boolean parameterMode
    ) {
        try {
            return container.extension(entryType).asMap();
        } catch (IllegalStateException ex) {
            throw incomplete(ownerType, parameterMode,
                "Map<String, " + entryType.getSimpleName() + ">", ex);
        }
    }

    private static IllegalStateException incomplete(
        Class<?> ownerType, boolean parameterMode, String type,
        IllegalStateException cause
    ) {
        String point = parameterMode ? "constructor parameter" : "@Inject field";
        return new IllegalStateException(
            "Cannot inject " + type + " into " + ownerType.getName()
                + " (" + point + "): " + cause.getMessage(),
            cause
        );
    }

    /**
     * Resolves a service explicitly qualified by {@code @Inject("id")} on a
     * {@code List}/{@code Map}/{@code Supplier} injection point: prefers a
     * bound service of that exact type/id, falling back to the contributed
     * view when no such binding exists.
     */
    private Object resolveById(
        BindingImpl<?> owner,
        Class<?> ownerType,
        Class<?> targetType,
        AnnotationLookup lookup
    ) {
        String id = resolveId(lookup);
        if (id == null) {
            return null;
        }
        // Selection first: only an absent type/id falls back to contributions.
        // A provider's own MissingBindingException must propagate, exactly as
        // OptionalBinding now does.
        BindingImpl<?> binding = container.bindingIndex().find(targetType, id);
        if (binding == null) {
            return null;
        }
        validateScopeBeforeResolution(owner, ownerType, binding);
        return container.get(targetType, id);
    }

    private static AnnotationLookup of(BeanProperty property) {
        return new AnnotationLookup(property.annotations());
    }

    private static AnnotationLookup of(BeanParameter parameter) {
        return new AnnotationLookup(parameter.annotations());
    }

    /**
     * The annotations at one injection point. Both sources
     * ({@link BeanProperty}, {@link BeanParameter}) expose them as a plain
     * array, so lookup is a single scan.
     */
    private record AnnotationLookup(Annotation[] all) {

        <A extends Annotation> Optional<A> annotation(Class<A> type) {
            for (Annotation annotation : all) {
                if (type.isInstance(annotation)) {
                    return Optional.of(type.cast(annotation));
                }
            }
            return Optional.empty();
        }
    }

    private Logger resolveLogger(Class<?> ownerType, AnnotationLookup lookup) {
        String id = resolveId(lookup);
        // Through the container, like SymbolSource and Coercer: a module that
        // binds its own primary LoggerSource must be honored here too.
        LoggerSource loggers = container.get(LoggerSource.class);
        return id == null
            ? loggers.get(Objects.requireNonNull(ownerType, "ownerType"))
            : loggers.get(id);
    }

    private static boolean hasInjectionAnnotation(AnnotationLookup lookup) {
        return lookup.annotation(Inject.class).isPresent();
    }

    private static boolean hasSymbolAnnotation(AnnotationLookup lookup) {
        return lookup.annotation(Symbol.class).isPresent();
    }

    private String resolveId(AnnotationLookup lookup) {
        return normalizedId(lookup.annotation(Inject.class).orElse(null));
    }

    private Object resolveSymbolValue(AnnotationLookup lookup, Class<?> targetType) {
        // Resolve SymbolSource/Coercer through the container so a primary
        // override is honored at every injection site (constructor, field,
        // @Symbol) instead of hard-coding the built-in instance.
        var symbol = lookup.annotation(Symbol.class);
        if (symbol.isEmpty()) {
            return null;
        }
        String val = symbol.get().value();
        SymbolSource symbols = container.get(SymbolSource.class);
        // ${...} template → expand (supports defaults and variable composition)
        // Plain key      → resolve (missing = fail-fast)
        String raw = val.contains("${") ? symbols.expand(val) : symbols.resolve(val);
        return coerceConfiguredValue(targetType, raw);
    }

    /**
     * Coerces one configured value to its injection type in a single step.
     * Custom shapes bridge from the raw string directly: a
     * {@code CoerceRule<String, T>} parses the whole value in one rule.
     */
    private Object coerceConfiguredValue(Class<?> targetType, Object rawValue) {
        try {
            return container.get(Coercer.class).coerce(rawValue, targetType);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                "Cannot coerce configured value '" + rawValue + "' to " + targetType.getName(),
                e
            );
        }
    }

    /**
     * Per-container warn-once registry for unrecognized injection-point
     * annotations — instance-scoped so embedded multi-container apps don't
     * share dedup state (and a closed container's set can't suppress another
     * container's warnings).
     */
    private final Set<String> markerWarned = ConcurrentHashMap.newKeySet();

    private Object resolveValue(
        BindingImpl<?> owner,
        Class<?> ownerType,
        AnnotationLookup lookup,
        Type memberType,
        Class<?> targetType,
        boolean parameterMode
    ) {
        // A Logger is the implicit default only when the injection point does
        // not ask for configuration. @Symbol on a Logger must take the normal
        // symbol path, and @Inject + @Symbol must still hit the conflict check
        // in resolveInjected.
        if (targetType == Logger.class
                && !hasSymbolAnnotation(lookup)
                && (parameterMode || hasInjectionAnnotation(lookup))) {
            return resolveLogger(ownerType, lookup);
        }
        // List<Foo> / Map<String, Foo> / Supplier<...> / Extension<Foo> —
        // resolved from the contribution mechanism. Must precede
        // resolveInjected so @Inject on these types does not attempt a broken
        // container.get(...).
        Object contributed = resolveContributed(
            owner, ownerType, memberType, targetType, lookup, parameterMode);
        if (contributed != null) {
            return contributed;
        }
        Object injected = resolveInjected(owner, ownerType, lookup, targetType);
        if (injected != null) {
            return injected;
        }
        if (hasSymbolAnnotation(lookup)) {
            // A configured value coerced to null is still the resolved value;
            // do not fall through to service lookup for a constructor parameter.
            return resolveSymbolValue(lookup, targetType);
        }
        if (!parameterMode) {
            return null;
        }
        // Constructor parameters may carry marker annotations without @Inject.
        // A plain String parameter resolves container.get(String.class) via the
        // same marker/scope path as every other type — no special case that
        // would skip scope-compatibility validation.
        return resolveService(owner, ownerType, lookup, targetType);
    }

    private Object resolveInjected(
        BindingImpl<?> owner,
        Class<?> ownerType,
        AnnotationLookup lookup,
        Class<?> targetType
    ) {
        if (!hasInjectionAnnotation(lookup)) {
            return null;
        }
        if (hasSymbolAnnotation(lookup)) {
            throw new IllegalArgumentException(
                "Cannot combine service injection and @Symbol on "
                    + ownerType.getName()
            );
        }
        String id = resolveId(lookup);
        if (id != null) {
            validateScopeBeforeResolution(
                owner, ownerType, container.bindingIndex().find(targetType, id));
            return container.get(targetType, id);
        }
        // No explicit id — try marker-based resolution
        return resolveService(owner, ownerType, lookup, targetType);
    }

    private Object resolveService(
        BindingImpl<?> owner,
        Class<?> ownerType,
        AnnotationLookup lookup,
        Class<?> targetType
    ) {
        Set<Class<? extends Annotation>> markers = resolveMarkers(ownerType, lookup);
        // Validate before realization: a singleton owner directly injecting a
        // boundary-scoped concrete class must get the dedicated diagnostic even
        // when no scope is open (otherwise "No open scope" from realize() masks
        // the real contract violation). The binding validated is the one the
        // selection below will actually pick — markers choose for a
        // multi-binding interface.
        @SuppressWarnings("unchecked")
        Class<? extends Annotation>[] markerArr =
                markers.toArray(new Class[0]);
        BindingImpl<?> selected = markers.isEmpty()
            ? uniqueOrNull(targetType)
            : container.markerIndex().findByMarker(targetType, markerArr);
        validateScopeBeforeResolution(owner, ownerType, selected);
        Object service;
        if (!markers.isEmpty()) {
            service = container.get(targetType, markerArr);
        } else {
            service = container.get(targetType);
        }
        return service;
    }

    /**
     * Scans the injection point for annotations that are known markers.
     * Returns the set of marker annotations found.
     *
     * <p>Annotations that are neither framework annotations nor known markers
     * are ignored with a warning — they may be markers the binding forgot to
     * register via {@code .marker(...)}, which would otherwise resolve the
     * wrong service silently. Each (annotation, owner) pair is warned about
     * only once so prototype-heavy code does not flood the log.
     */
    private Set<Class<? extends Annotation>> resolveMarkers(
            Class<?> ownerType,
            AnnotationLookup lookup
    ) {
        Set<Class<? extends Annotation>> result = new HashSet<>();
        for (Annotation ann : lookup.all()) {
            Class<? extends Annotation> annType = ann.annotationType();
            // Skip framework annotations that aren't markers
            if (annType == Inject.class || annType == Symbol.class) {
                continue;
            }
            // Check if this annotation is a known marker
            if (container.markerIndex().isKnownMarker(annType)) {
                result.add(annType);
            } else if (markerWarned.add(annType.getName() + "#" + ownerType.getName())) {
                LOG.warn(
                    "Ignoring unrecognized annotation {} at an injection point on {}; "
                        + "register it with .marker({}.class) on the binding, "
                        + "or remove it from the injection point",
                    annType.getName(),
                    ownerType.getName(),
                    annType.getSimpleName()
                );
            }
        }
        return result;
    }

    /**
     * Create-path fallback: a caller-owned instance from
     * {@code Container.create} has no binding, so the owner scope is guessed
     * from the type — the exact binding, then the interface hierarchy, then
     * the superclass chain. Only singleton owners are validated; anything
     * unresolvable (or ambiguous) skips validation rather than failing.
     */
    private BindingImpl<?> findOwnerBinding(Class<?> ownerType) {
        BindingImpl<?> exact = uniqueOrNull(ownerType);
        if (exact != null) return exact;
        // Check full interface hierarchy (direct + super-interfaces)
        Set<Class<?>> visited = new HashSet<>();
        BindingImpl<?> b = findSingletonInterface(ownerType, visited);
        if (b != null) return b;
        // Check superclass chain (stop before Object)
        for (Class<?> sup = ownerType.getSuperclass();
             sup != null && sup != Object.class;
             sup = sup.getSuperclass()) {
            b = uniqueOrNull(sup);
            if (b != null && b.scope() == Scope.SINGLETON) return b;
            b = findSingletonInterface(sup, visited);
            if (b != null) return b;
        }
        return null;
    }

    private BindingImpl<?> findSingletonInterface(Class<?> type, Set<Class<?>> visited) {
        for (Class<?> iface : type.getInterfaces()) {
            if (!visited.add(iface)) continue;
            BindingImpl<?> b = uniqueOrNull(iface);
            if (b != null && b.scope() == Scope.SINGLETON) return b;
            b = findSingletonInterface(iface, visited);
            if (b != null) return b;
        }
        return null;
    }

    /**
     * Create-path fallback lookup: must not be louder than the thing it
     * validates — an interface implemented by several bindings (a contributed
     * {@code HttpFilter}, say) is simply {@code null} here, and the real
     * selection happens at the {@code get} below, reporting ambiguity in its
     * own terms. On the realize path the owner binding is passed down
     * directly and this guesswork is skipped entirely.
     */
    @SuppressWarnings("unchecked")
    private BindingImpl<?> uniqueOrNull(Class<?> type) {
        try {
            return container.bindingIndex().findUnique((Class<Object>) type);
        } catch (AmbiguousBindingException ambiguous) {
            return null;
        }
    }

    private void validateScopeBeforeResolution(
        BindingImpl<?> owner,
        Class<?> ownerType,
        BindingImpl<?> targetBinding
    ) {
        if (targetBinding == null) {
            return;
        }
        Class<?> targetType = targetBinding.type();
        // The binding being realized names its own scope — no guessing. Only
        // a caller-owned instance (owner == null) falls back to the type
        // heuristic, which can neither see multi-bound ambiguity nor the
        // prototype binding actually being built.
        BindingImpl<?> ownerBinding = owner != null ? owner : findOwnerBinding(ownerType);
        if (ownerBinding == null || ownerBinding.scope() != Scope.SINGLETON) {
            return;
        }
        boolean targetIsInterface = targetType.isInterface();
        if (targetBinding.scope() == Scope.BOUNDARY) {
            if (!targetIsInterface) {
                throw new IllegalStateException(
                    "Singleton service " + ownerType.getName()
                        + " cannot directly inject boundary-scoped concrete class "
                        + targetType.getName()
                        + ". Use an interface with proxy support instead."
                );
            }
            // A boundary-scoped interface binding is genuinely safe in a
            // singleton: the proxy resolves per-scope, so each thread gets
            // its own target.
            return;
        }
        // @NotThreadSafe is enforced through the interface too. A singleton-scoped
        // proxy caches exactly one target, and a PROTOTYPE instance injected into
        // a singleton holder is held by that one holder — declaring an interface
        // does not launder the marker. (.to(impl) copies the impl's class
        // markers onto the interface-keyed binding, so the binding is the
        // source of truth here.)
        if (targetBinding.markers().contains(NotThreadSafe.class)) {
            throw new IllegalStateException(
                "Singleton service " + ownerType.getName() + " cannot inject "
                    + "@NotThreadSafe " + targetType.getName()
                    + (targetIsInterface
                        ? " (bound to a @NotThreadSafe implementation)" : "")
                    + " — the singleton shares it across threads, and the "
                    + "interface proxy holds one target, so proxying does not "
                    + "change that. Remove the marker once the implementation "
                    + "is verified thread-safe, bind it Scope.BOUNDARY (then the "
                    + "proxy resolves per thread), or inject it into a "
                    + "prototype/boundary-scoped holder."
            );
        }
    }

    /** The trimmed {@code @Inject("id")} value, or {@code null} when absent or blank. */
    private static String normalizedId(Inject inject) {
        if (inject == null) {
            return null;
        }
        String value = inject.value().trim();
        return value.isEmpty() ? null : value;
    }

}
