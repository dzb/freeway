package com.jujin.freeway.http.metrics;

import com.jujin.freeway.boot.AppRuntime;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.commons.metrics.Metrics;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.http.HttpServer;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MetricsModule} is the generic HTTP-side metrics install: it makes
 * {@code /metrics} serve the same registry the framework counters use without
 * requiring any cloud module.
 */
class MetricsModuleTest {

    @BeforeEach
    void randomPort() {
        System.setProperty(HttpModule.ConfigKeys.SERVER_PORT, "0");
    }

    @AfterEach
    void clearProperties() {
        System.clearProperty(HttpModule.ConfigKeys.SERVER_PORT);
    }

    @Test
    void servesMetricsFromTheActiveRegistryWithoutCloud() throws Exception {
        try (AppRuntime app = FreewayApp.create(
                new HttpModule(), new MetricsModule(),
                binder -> binder.contribute(Route.class)
                    .add("test.metrics.ping", Route.get("/ping", ctx -> ctx.sendText(200, "pong"))))
            .start()) {
            int port = app.get(HttpServer.class).port();
            HttpResponse<String> ping = get(port, "/ping");
            assertEquals(200, ping.statusCode());

            app.get(Metrics.class).counter("hits").increment();
            HttpResponse<String> metrics = get(port, "/metrics");
            assertEquals(200, metrics.statusCode());
            assertTrue(metrics.body().contains("# TYPE hits counter"), metrics.body());
            assertTrue(metrics.body().contains("\nhits 1"), metrics.body());
            assertTrue(metrics.body().contains("freeway_http_requests_total"),
                "HTTP engine metrics must reach /metrics: " + metrics.body());
        }
    }

    @Test
    void snapshotResolvesAndRendersTheModuleRegistry() {
        try (Container container = Freeway.create(MetricsModule.class)) {
            container.get(Metrics.class).counter("hits").add(2);
            assertTrue(container.get(MetricsSnapshot.class).prometheusText().contains("hits 2"));
        }
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }
}
