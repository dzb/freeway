package com.jujin.freeway.flow;

import java.util.concurrent.ExecutorService;

/**
 * Default flow driver — resolves the v3 task/condition vocabulary:
 *
 * <ul>
 *   <li>inline {@link TaskHandler}/{@link ConditionHandler} → executed directly</li>
 *   <li>{@code @name} → the {@link HandlerResolver} supplied by the assembly</li>
 *   <li>{@code #graphId} → run the sub-graph</li>
 * </ul>
 *
 * <p>Conditions additionally accept a bare expression (evaluated by
 * {@link ExprEvaluator}); tasks do not. Anything else fails — the vocabulary
 * is closed, and a bad reference is a boot-time graph error, never a runtime
 * guess. Static values are not tasks: nodes carry them in {@code data}.</p>
 */
public final class FlowDriverDefault implements FlowDriver {
    /**
     * Resolves an {@code @name} handler. The driver owns the task/condition
     * vocabulary but not the lookup mechanism, so the assembly decides whether
     * that lookup is a container, a static map or something else.
     */
    @FunctionalInterface
    public interface HandlerResolver {
        /**
         * @param type requested handler type
         * @param id binding id, without the leading {@code @}
         * @param kind {@code "task"} or {@code "condition"}, for diagnostics
         * @return the handler, or {@code null} when it is missing
         */
        Object resolve(Class<?> type, String id, String kind);
    }

    private static final FlowDriverDefault INSTANCE = new FlowDriverDefault(null, null);

    private final HandlerResolver resolver;
    private final ExecutorService executor;

    public FlowDriverDefault(HandlerResolver resolver, ExecutorService executor) {
        this.resolver = resolver;
        this.executor = executor;
    }

    /** Standalone instance: inline handlers and {@code #graphId} only. */
    public static FlowDriverDefault instance() {
        return INSTANCE;
    }

    @Override
    public ExecutorService executor() {
        return executor;
    }

    // --- condition ---

    @Override
    public boolean handleCondition(FlowExecution execution, ConditionDesc condition) throws Throwable {
        if (condition.handler() != null) {
            return condition.handler().test(execution.context());
        }
        String description = condition.description();
        if (description != null && description.startsWith("@")) {
            return resolveHandler(description, ConditionHandler.class, "condition")
                .test(execution.context());
        }
        return ExprEvaluator.evalCondition(description, execution.context().data());
    }

    // --- task ---

    @Override
    public void handleTask(FlowExecution execution, TaskDesc task) throws Throwable {
        if (task.isEmpty()) {
            return;
        }
        if (task.handler() != null) {
            task.handler().run(execution.context(), task.node());
            return;
        }
        String description = task.description();
        if (task.isGraphRef()) {
            execution.runGraph(execution.engine().require(description.substring(1)));
            return;
        }
        if (task.isHandlerRef()) {
            resolveHandler(description, TaskHandler.class, "task")
                .run(execution.context(), task.node());
            return;
        }
        throw new IllegalArgumentException(
            "Unsupported task description '" + description + "' on node '"
                + task.node().id() + "' — the vocabulary is @name, #graphId or"
                + " an inline handler; static values belong in the node's"
                + " data field");
    }

    /**
     * Resolves an {@code @name} description to a handler of the required
     * type. Shared by condition and task resolution — they differ only in
     * the error wording (kind) and the target interface.
     */
    private <T> T resolveHandler(String description, Class<T> type, String kind) {
        String beanName = description.substring(1);
        if (resolver == null) {
            throw new IllegalStateException(
                "No handler resolver configured — @name resolution requires one. "
                    + "Construct FlowDriverDefault with a HandlerResolver, or "
                    + "install FlowModule for container-backed resolution.");
        }
        Object handler = resolver.resolve(type, beanName, kind);
        if (handler == null) {
            throw new IllegalStateException(missingHandlerMessage(type, beanName, kind));
        }
        return type.cast(handler);
    }

    /**
     * The missing-handler diagnostic shared with the assembly's resolver, so
     * a container miss and a resolver miss read the same.
     */
    static String missingHandlerMessage(Class<?> type, String beanName, String kind) {
        return "No " + kind + " handler is bound with id '" + beanName
            + "' — bind it with binder.bind(" + type.getSimpleName()
            + ".class).id(\"" + beanName + "\") or contribute it with"
            + " an explicit id";
    }
}
