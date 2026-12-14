package com.jujin.freeway.cloud.rpc;

import com.jujin.freeway.boot.AppRuntime;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.cloud.CloudHookIds;
import com.jujin.freeway.cloud.CloudModule.ConfigKeys;
import com.jujin.freeway.cloud.CloudModule;
import com.jujin.freeway.cloud.discovery.ServiceEndpoint;
import com.jujin.freeway.cloud.discovery.ServiceInstance;
import com.jujin.freeway.cloud.discovery.ServiceRegistry;
import com.jujin.freeway.cloud.discovery.TestDiscoveryModule;
import com.jujin.freeway.cloud.rpc.internal.RpcTarget;
import com.jujin.freeway.commons.json.JsonCodecDefault;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.http.HttpServer;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wiring contracts of the export declaration: what the framework guarantees
 * once an application declares {@link RpcExport} — and what it refuses to
 * start with.
 *
 * <p>The endpoint serves the handlers the container resolved (injected, one
 * instance, container-owned lifecycle) and nothing else: only declared
 * mappings exist, and every wiring mistake that can be seen at startup stops
 * the boot with an actionable message.
 */
class RpcExportWiringTest {

    public static class UserHandlers {
        public String greet(String name) { return "hi " + name; }
    }

    public record UserDto(String name, int age) {}

    /** Non-scalar parameters: the endpoint must re-bind them per declaration. */
    public static class ProfileHandlers {
        public String save(UserDto user) { return "saved:" + user.name() + ":" + user.age(); }

        public int totalAge(List<UserDto> users) {
            return users.stream().mapToInt(UserDto::age).sum();
        }

        public UserDto birthday(UserDto user) {
            return new UserDto(user.name(), user.age() + 1);
        }

        @SafeVarargs
        public final int batchAge(List<UserDto>... batches) {
            return java.util.Arrays.stream(batches).mapToInt(this::totalAge).sum();
        }

        public String join(String... parts) { return String.join("+", parts); }
    }

    public interface BatchApi {
        int sum(String label, int... values);
        List<UserDto> profiles();
    }

    public static class BatchHandlers implements BatchApi {
        public int sum(String label, int... values) { return java.util.Arrays.stream(values).sum(); }
        public List<UserDto> profiles() { return List.of(new UserDto("ada", 29)); }
    }

    public static class OtherHandlers {
        public String charge(String id) { return "charged:" + id; }
    }

    /** Counts its own calls, so the test can see handler identity across calls. */
    public static class Counter {
        private int hits;

        public synchronized String next() { return "hit-" + (++hits); }
    }

    /** Handler with a dependency: only container resolution can build it. */
    public static class InjectedHandlers {
        private final Counter counter;

        @Inject
        public InjectedHandlers(Counter counter) { this.counter = counter; }

        public String hit() { return counter.next(); }
    }

    /** The declared surface: one method. */
    public interface Greeter {
        String greet(String name);
    }

    /** The bound implementation, whose public surface is wider than the declaration. */
    public static class WideGreeter implements Greeter {
        @Override
        public String greet(String name) { return "hi " + name; }

        /** Not on {@link Greeter}: declaring the mapping must not expose it. */
        public String internal(String secret) { return "leaked:" + secret; }
    }

    /** Two public methods with one name: the positional wire cannot split them. */
    public static class OverloadedHandlers {
        public String pick(String a) { return a; }
        public String pick(String a, String b) { return a + b; }
    }

    private AppRuntime app;

    @AfterEach
    void stop() {
        if (app != null) {
            app.close();
            app = null;
        }
        System.clearProperty(HttpModule.ConfigKeys.SERVER_PORT);
        System.clearProperty(RpcModule.ConfigKeys.RPC_REQUEST_TIMEOUT);
        System.clearProperty(HttpModule.ConfigKeys.MAX_BODY_SIZE);
    }

    private AppRuntime run(ModuleEx... modules) {
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, "0");
        ModuleEx[] composed = new ModuleEx[modules.length + 3];
        composed[0] = new HttpModule();
        composed[1] = new CloudModule();
        composed[2] = new TestDiscoveryModule();
        System.arraycopy(modules, 0, composed, 3, modules.length);
        return FreewayApp.run(composed);
    }

    private static void pointDiscoveryAt(AppRuntime app, String serviceId) {
        HttpServer web = app.get(HttpServer.class);
        app.get(ServiceRegistry.class).register(ServiceInstance.of(
            serviceId, "i1", ServiceEndpoint.of("http", web.host(), web.port()), Map.of()));
    }

    /** The module an application writes: bind the handler, declare the export. */
    static class UserExports implements ModuleEx {
        @Override
        public void bind(Binder binder) {
            binder.bind(UserHandlers.class);
            binder.contribute(RpcExport.class).add(RpcExport.of("user", UserHandlers.class));
        }
    }

    @Test
    void endpointServesTheContainerResolvedHandler() throws Exception {
        app = run(new ModuleEx() {
            @Override
            public void bind(Binder binder) {
                binder.bind(Counter.class);
                binder.bind(InjectedHandlers.class);
                binder.contribute(RpcExport.class)
                    .add(RpcExport.of("count", InjectedHandlers.class));
            }
        });
        pointDiscoveryAt(app, "target");

        var caller = app.get(RemoteCaller.class);
        // Constructor injection happened (the handler has no default constructor)
        // and both calls reached the same container-managed instance: the
        // endpoint serves the service, not a per-request copy.
        assertEquals("hit-1", caller.invoke("target", "count", "hit", List.of(), String.class));
        assertEquals("hit-2", caller.invoke("target", "count", "hit", List.of(), String.class));
    }

    @Test
    void unexportedMappingAnswersNotFound() throws Exception {
        app = run(new UserExports());
        pointDiscoveryAt(app, "target");

        // "order" was never declared, even though a handler type for it exists
        // in this test — export is explicit, so it stays unreachable.
        var caller = app.get(RemoteCaller.class);
        var ex = assertThrows(RpcException.class, () ->
            caller.invoke("target", "order", "charge", List.of("9"), String.class));
        assertEquals(404, ex.status(),
            "an undeclared mapping must not become reachable by accident");
    }

    @Test
    void unknownMappingWithNoExportsAnswersNotFoundInsteadOfMissingCodec500() throws Exception {
        app = run();

        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + app.get(HttpServer.class).port()
                            + "/rpc/user/greet"))
                    .header("X-RPC-Version", RemoteCaller.VERSION)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("[]"))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(404, response.statusCode(),
                "an undeclared mapping answers 404 even when the server exports nothing: "
                    + response.body());
        }
    }

    @Test
    void oversizedRequestBodyMapsToPayloadTooLargeNotMalformedArguments() {
        System.setProperty(HttpModule.ConfigKeys.MAX_BODY_SIZE, "64");
        app = run(new UserExports());
        pointDiscoveryAt(app, "target");

        RpcException failure = assertThrows(RpcException.class, () ->
            app.get(RemoteCaller.class).invoke("target", "user", "greet",
                List.of("x".repeat(200)), String.class));

        assertEquals(413, failure.status(),
            "BodyTooLargeException must reach the HTTP error mapper as 413, got: "
                + failure.getMessage());
    }

    @Test
    void declaredExportIsReachableOverTheFrameworkRoute() throws Exception {
        app = run(new UserExports());
        pointDiscoveryAt(app, "target");

        String reply = app.get(RemoteCaller.class)
            .invoke("target", "user", "greet", List.of("bob"), String.class);
        assertEquals("hi bob", reply);
    }

    @Test
    void nonScalarArgumentsReBindToTheDeclaredParameterTypes() throws Exception {
        // Regression: decodeArgs passed container arguments through as raw
        // Map/List and its comment claimed a coercion the dispatch did not
        // perform — every DTO parameter died as a ClassCastException reported
        // as a *business* failure, indistinguishable from the handler's own.
        app = run(new ModuleEx() {
            @Override
            public void bind(Binder binder) {
                binder.bind(ProfileHandlers.class);
                binder.contribute(RpcExport.class)
                    .add(RpcExport.of("profile", ProfileHandlers.class));
            }
        });
        pointDiscoveryAt(app, "target");
        var caller = app.get(RemoteCaller.class);

        assertEquals("saved:bob:42", caller.invoke("target", "profile", "save",
            List.of(new UserDto("bob", 42)), String.class));
        assertEquals(90, caller.invoke("target", "profile", "totalAge",
            List.of(List.of(new UserDto("a", 40), new UserDto("b", 50))), Integer.class));
        assertEquals(new UserDto("bob", 43), caller.invoke("target", "profile", "birthday",
            List.of(new UserDto("bob", 42)), UserDto.class));
        assertEquals("a+b", caller.invoke("target", "profile", "join",
            List.of("a", "b"), String.class));
    }

    private BatchApi batchProxy() throws Exception {
        app = run(new ModuleEx() {
            @Override
            public void bind(Binder binder) {
                binder.bind(BatchHandlers.class);
                binder.contribute(RpcExport.class).add(RpcExport.of("batch", BatchHandlers.class));
            }
        });
        pointDiscoveryAt(app, "target");
        return RemoteProxyFactory.of(app.get(RemoteCaller.class))
            .withServiceId("target").withMapping("batch").build(BatchApi.class);
    }

    @Test
    void typedProxyUnpacksJavaVarargsIntoRpcArguments() throws Exception {
        var api = batchProxy();
        assertEquals(6, api.sum("three", 1, 2, 3));
        assertEquals(0, api.sum("none"));
    }

    @Test
    void typedProxyDecodesTheDeclaredResultElements() throws Exception {
        assertEquals(new UserDto("ada", 29), batchProxy().profiles().getFirst());
    }

    @Test
    void exportedVarargsRetainGenericElementTypes() throws Exception {
        app = run(new ModuleEx() {
            @Override
            public void bind(Binder binder) {
                binder.bind(ProfileHandlers.class);
                binder.contribute(RpcExport.class).add(RpcExport.of("profile", ProfileHandlers.class));
            }
        });
        pointDiscoveryAt(app, "target");
        assertEquals(60, app.get(RemoteCaller.class).invoke("target", "profile", "batchAge",
            List.of(List.of(new UserDto("a", 20)), List.of(new UserDto("b", 40))), Integer.class));
    }

    @Test
    void argumentArityMismatchIsAProtocolRejection() {
        // The decode happens before dispatch: a mismatch is the caller and
        // the export disagreeing, not the handler failing — it must not
        // reach the business-failure boundary.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> RpcEndpoint.decodeArgs("[\"a\",\"b\"]",
                UserHandlers.class.getMethod("greet", String.class), new JsonCodecDefault()));
        assertTrue(ex.getMessage().contains("the caller and the export disagree"),
            "got: " + ex.getMessage());
    }

    @Test
    void duplicateMappingFailsStartup() {
        // Two declarations of one mapping would leave the second handler
        // unreachable (the first one owns the name), so it stops startup
        // instead of silently serving one of them.
        IllegalStateException failure = assertThrows(IllegalStateException.class, () ->
            run(new UserExports(), new ModuleEx() {
                @Override
                public void bind(Binder binder) {
                    binder.bind(OtherHandlers.class);
                    binder.contribute(RpcExport.class)
                        .add(RpcExport.of("user", OtherHandlers.class));
                }
            }));

        assertTrue(chainMessages(failure).contains("exported twice"),
            "the failure must name the collision, got: " + chainMessages(failure));
    }

    @Test
    void overloadedHandlerMethodFailsStartup() {
        // Positional arguments cannot disambiguate overloads: serving one of
        // them silently would be a coin flip, so the boot stops instead.
        IllegalStateException failure = assertThrows(IllegalStateException.class, () ->
            run(new ModuleEx() {
                @Override
                public void bind(Binder binder) {
                    binder.bind(OverloadedHandlers.class);
                    binder.contribute(RpcExport.class)
                        .add(RpcExport.of("picky", OverloadedHandlers.class));
                }
            }));

        assertTrue(chainMessages(failure).contains("overloads"),
            "the failure must explain the positional contract, got: " + chainMessages(failure));
    }

    @Test
    void unboundExportTypeFailsStartupWithTheFix() {
        IllegalStateException failure = assertThrows(IllegalStateException.class, () ->
            run(new ModuleEx() {
                @Override
                public void bind(Binder binder) {
                    // Declared but never bound: the handler cannot be resolved.
                    binder.contribute(RpcExport.class)
                        .add(RpcExport.of("ghost", UserHandlers.class));
                }
            }));

        String message = chainMessages(failure);
        assertTrue(message.contains("not bound") && message.contains("binder.bind(UserHandlers.class)"),
            "the failure must say what to add, got: " + message);
    }

    @Test
    void routeIsImmuneToHookOrdering() throws Exception {
        // A hook that resolves HttpServer before the export hook freezes the
        // route index early. The export route is contributed at bind time, so
        // it is already in that index — this is the property that replaced the
        // "add a route from a hook" design, which would have lost the route
        // silently here.
        app = run(new UserExports(), new ModuleEx() {
            @Override
            public void bind(Binder binder) {
                binder.contribute(RuntimeHook.class)
                    .add("test.freeze-routes-early", new RuntimeHook() {
                        @Override
                        public void start(Container container) {
                            container.get(HttpServer.class);
                        }

                    })
                    .before(CloudHookIds.RPC);
            }
        });
        pointDiscoveryAt(app, "target");

        String reply = app.get(RemoteCaller.class)
            .invoke("target", "user", "greet", List.of("ada"), String.class);
        assertEquals("hi ada", reply,
            "the export route must survive an early route-index freeze");
    }

    /**
     * Every message in a startup failure's cause chain, joined — the runtime
     * wraps hook failures, and the actionable text sits on the framework's own
     * exception, not necessarily on the deepest cause.
     */
    private static String chainMessages(Throwable failure) {
        StringBuilder all = new StringBuilder();
        for (Throwable current = failure; current != null; current = current.getCause()) {
            all.append(current.getMessage()).append(" | ");
        }
        return all.toString();
    }

    @Test
    void surfaceComesFromTheDeclaredTypeNotFromTheInstanceClass() {
        // Direct check, because an interface binding is handed over as a JDK
        // proxy (which implements only the interface) and would hide the
        // difference: RpcTarget must read the declared type's methods, so a
        // wider implementation cannot widen the exported surface. Reading
        // handler.getClass() exported `internal` here.
        RpcTarget target = RpcTarget.of(RpcExport.of("greet", Greeter.class), new WideGreeter());

        assertNotNull(target.method("greet"), "the declared method is served");
        assertNull(target.method("internal"),
            "a method that is not on the declared type must not be exported");
    }
}
