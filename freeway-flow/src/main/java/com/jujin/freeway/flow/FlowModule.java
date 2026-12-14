package com.jujin.freeway.flow;

import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.commons.util.ContextCarrier;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.MissingBindingException;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.Scope;
import com.jujin.freeway.ioc.annotation.Builtin;
import com.jujin.freeway.ioc.annotation.Marker;
import com.jujin.freeway.ioc.event.EventBus;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Freeway IoC adapter for the Flow engine: assembles the engine from
 * container contributions. This module is the only flow class that touches
 * IoC; the engine and {@link FlowDriverDefault} stay container-free.
 *
 * <ul>
 *   <li>{@link FlowEngine} is a singleton; its driver map is built from the
 *       contributed {@link FlowDriver}s over a built-in {@code "default"}
 *       whose {@link FlowDriverDefault.HandlerResolver} resolves against this
 *       container</li>
 *   <li>graph tasks and conditions reference container handlers as
 *       {@code @name} — resolved through {@code container.get(type, name)},
 *       so any {@link TaskHandler}/{@link ConditionHandler} bound or
 *       contributed with an explicit id is reachable</li>
 *   <li>contributed {@link FlowInterceptor}s form the engine's interceptor
 *       chain in extension order — the chain is fixed at load; nothing can
 *       add or remove an interceptor while runs are in flight</li>
 *   <li>a contributed driver with id {@code "default"} overrides the built-in
 *       (the usual {@code .primary()} seam)</li>
 *   <li>every {@link FlowContext#eventBus()} publish is also forwarded to the
 *       application's {@link EventBus} under {@code "flow." + topic} — the
 *       correlation-free bridge between the execution-scoped bus and the
 *       process-scoped one. Standalone {@code FlowEngine.create()}
 *       assemblies have no application bus and forward nothing.</li>
 * </ul>
 */
@Marker(Builtin.class)
public final class FlowModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(FlowModule.class);

    @Override
    public void bind(Binder binder) {
        binder.bind(FlowEngine.class)
            .to(container -> {
                Map<String, FlowDriver> driverMap = new HashMap<>();
                driverMap.put("default", new FlowDriverDefault((type, id, kind) -> {
                    try {
                        return container.get(type, id);
                    } catch (MissingBindingException e) {
                        throw new IllegalStateException(
                            FlowDriverDefault.missingHandlerMessage(type, id, kind), e);
                    }
                }, null));
                Map<String, FlowDriver> contributed =
                    container.extension(FlowDriver.class).asMap();
                if (contributed.containsKey("default")) {
                    LOG.warn("Contributed driver with id 'default' overrides the built-in FlowDriverDefault");
                }
                driverMap.putAll(contributed);
                List<FlowInterceptor> interceptors =
                    container.extension(FlowInterceptor.class).all();
                EventBus events = container.get(EventBus.class);
                ContextCarrier carrier = container.isActiveBindingMarked(ContextCarrier.class)
                    ? container.get(ContextCarrier.class)
                    : null;
                return FlowEngine.create(driverMap, interceptors,
                    (topic, payload) -> events.publishTopic("flow." + topic, payload), carrier);
            })
            .scope(Scope.SINGLETON);
    }
}
