package com.jujin.freeway.cloud.rpc;

import com.jujin.freeway.cloud.rpc.ResilienceModule;
import com.jujin.freeway.cloud.CloudModule;
import com.jujin.freeway.cloud.discovery.TestDiscoveryModule;
import com.jujin.freeway.cloud.CloudKeys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jujin.freeway.boot.AppRuntime;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.cloud.discovery.ServiceEndpoint;
import com.jujin.freeway.cloud.discovery.ServiceInstance;
import com.jujin.freeway.cloud.discovery.ServiceRegistry;
import com.jujin.freeway.http.HttpModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The aggregate resilience switch {@code freeway.cloud.rpc.resilience}:
 * {@code off} is a kill switch — no retry, NOOP breaker, unlimited limiter —
 * that overrides every fine-grained {@code rpc.*} resilience key; an unknown
 * value fails startup naming the key.
 */
class ResilienceKillSwitchTest {

    @BeforeEach
    void randomPort() {
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, "0");
    }

    @AfterEach
    void clearProperties() {
        System.clearProperty(HttpModule.ConfigKeys.SERVER_PORT);
        System.clearProperty(RpcModule.ConfigKeys.RPC_RESILIENCE);
        System.clearProperty(RpcModule.ConfigKeys.RPC_RETRY_MAX_ATTEMPTS);
        System.clearProperty(RpcModule.ConfigKeys.RPC_RETRY_BACKOFF_BASE);
        System.clearProperty(RpcModule.ConfigKeys.RPC_RATE_LIMIT_ENABLED);
        System.clearProperty(RpcModule.ConfigKeys.RPC_RATE_LIMIT_PER_SECOND);
        RpcHttpClientTest.CountingFailModule.reset();
    }

    @Test
    void offOverridesFineGrainedRetryKeys() {
        System.setProperty(RpcModule.ConfigKeys.RPC_RESILIENCE, "off");
        // A generous retry budget that the kill switch must ignore.
        System.setProperty(RpcModule.ConfigKeys.RPC_RETRY_MAX_ATTEMPTS, "5");
        System.setProperty(RpcModule.ConfigKeys.RPC_RETRY_BACKOFF_BASE, "10");
        try (AppRuntime app = FreewayApp.create(new RpcHttpClientTest.CountingFailModule(), new HttpModule()).add(CloudModule.class).add(new TestDiscoveryModule()).start()) {
            WebServerHolder.register(app, "failing");

            RpcException ex = assertThrows(RpcException.class, () ->
                app.get(RpcHttpClient.class).call("failing", RpcRequest.get("/api/fail")));
            assertEquals(1, RpcHttpClientTest.CountingFailModule.gets.get(),
                "off must override rpc.retry.max-attempts — ambiguous outcomes are not replayed");
        }
    }

    @Test
    void offIsTheMasterSwitchInTheRpcOnlyAssemblyToo() {
        System.setProperty(RpcModule.ConfigKeys.RPC_RESILIENCE, "off");
        // A generous retry budget the kill switch must ignore — here without
        // ResilienceModule installed, so the client's library defaults would
        // otherwise retry.
        System.setProperty(RpcModule.ConfigKeys.RPC_RETRY_MAX_ATTEMPTS, "5");
        System.setProperty(RpcModule.ConfigKeys.RPC_RETRY_BACKOFF_BASE, "10");
        try (AppRuntime app = FreewayApp.create(
                new RpcHttpClientTest.CountingFailModule(), new HttpModule())
            .add(new RpcModule())
            .add(new TestDiscoveryModule())
            .start()) {
            WebServerHolder.register(app, "failing");

            assertThrows(RpcException.class, () ->
                app.get(RpcHttpClient.class).call("failing", RpcRequest.get("/api/fail")));
            assertEquals(1, RpcHttpClientTest.CountingFailModule.gets.get(),
                "off is the master switch even without ResilienceModule: no library-default retry");
        }
    }

    @Test
    void offKeepsBreakerAndLimiterInert() {
        System.setProperty(RpcModule.ConfigKeys.RPC_RESILIENCE, "off");
        // Both would reject rapid calls on their own (1/s limiter, breaker
        // counting successes/failures) — under the kill switch neither fires.
        System.setProperty(RpcModule.ConfigKeys.RPC_RATE_LIMIT_ENABLED, "true");
        System.setProperty(RpcModule.ConfigKeys.RPC_RATE_LIMIT_PER_SECOND, "1");
        try (AppRuntime app = FreewayApp.create(new RpcHttpClientTest.EchoModule(), new HttpModule()).add(CloudModule.class).add(new TestDiscoveryModule()).start()) {
            WebServerHolder.register(app, "echo");
            RpcHttpClient client = app.get(RpcHttpClient.class);

            for (int i = 1; i <= 6; i++) {
                assertEquals(200,
                    client.call("echo", RpcRequest.get("/api/echo")).status(),
                    "call " + i + ": neither limiter nor breaker may reject under 'off'");
            }
        }
    }

    @Test
    void unknownModeValueFailsStartupNamingTheKey() {
        System.setProperty(RpcModule.ConfigKeys.RPC_RESILIENCE, "yolo");
        // The startup hook validates the mode before anything can use it —
        // run() itself must fail, naming the key and the offending value.
        IllegalStateException failure = assertThrows(IllegalStateException.class, () ->
            FreewayApp.create(new RpcHttpClientTest.EchoModule(), new HttpModule()).add(CloudModule.class).add(new TestDiscoveryModule()).start());
        assertTrue(rootMessage(failure).contains("rpc.resilience"),
            "the failure must name the key: " + rootMessage(failure));
        assertTrue(rootMessage(failure).contains("yolo"),
            "the failure must show the offending value: " + rootMessage(failure));
    }

    @Test
    void zeroMaxAttemptsFailsStartupNamingTheKey() {
        System.setProperty(RpcModule.ConfigKeys.RPC_RETRY_MAX_ATTEMPTS, "0");
        RuntimeException failure = assertThrows(RuntimeException.class, () ->
            FreewayApp.create(new RpcHttpClientTest.EchoModule(), new HttpModule()).add(CloudModule.class).add(new TestDiscoveryModule()).start());
        assertTrue(rootMessage(failure).contains("rpc.retry.max-attempts"),
            "the failure must name the key: " + rootMessage(failure));
        assertTrue(rootMessage(failure).contains("0"),
            "the failure must show the offending value: " + rootMessage(failure));
    }

    /** Scans the exception chain — the container may wrap binding failures. */
    private static String rootMessage(Throwable failure) {
        StringBuilder seen = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            seen.append(t.getMessage()).append(" | ");
        }
        return seen.toString();
    }

    /** Registers this app's own server as a service instance (test shortcut). */
    private static final class WebServerHolder {
        static void register(AppRuntime app, String serviceId) {
            var server = app.get(com.jujin.freeway.http.HttpServer.class);
            app.get(ServiceRegistry.class).register(
                ServiceInstance.of(serviceId, "i1",
                    ServiceEndpoint.of("http", server.host(), server.port()), java.util.Map.of()));
        }
    }
}
