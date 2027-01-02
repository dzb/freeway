package com.jujin.freeway.http.filter;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.jujin.freeway.http.TestExchange;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CorsFilterTest {
    @Test
    void addsHeadersForPreflight() throws Exception {
        CorsFilter filter = CorsFilter.defaults();
        TestExchange ctx = new TestExchange("OPTIONS", "/any")
            .requestHeader("Origin", "https://example.com")
            .requestHeader("Access-Control-Request-Method", "POST");

        filter.doFilter(ctx, e -> e.sendText(200, "ok"));

        assertEquals(204, ctx.status());
        assertEquals("*", ctx.responseHeader("Access-Control-Allow-Origin"));
        assertEquals("GET, POST, PUT, DELETE, PATCH, OPTIONS", ctx.responseHeader("Access-Control-Allow-Methods"));
    }

    @Test
    void noCorsHeadersOnPlainRequest() throws Exception {
        // A request without an Origin header is not a CORS request: the
        // filter must pass through without stamping CORS response headers.
        CorsFilter filter = CorsFilter.defaults()
            .withAllowedOrigins(List.of("https://example.com"))
            .withAllowCredentials(true);
        TestExchange ctx = new TestExchange("GET", "/api");

        filter.doFilter(ctx, e -> e.sendText(200, "ok"));

        assertEquals(200, ctx.status());
        assertEquals(null, ctx.responseHeader("Access-Control-Allow-Origin"));
        assertEquals(null, ctx.responseHeader("Access-Control-Allow-Credentials"),
            "Credentials header must not leak onto non-CORS responses");
    }

    @Test
    void wildcardDoesNotAddCorsHeadersWithoutOrigin() throws Exception {
        CorsFilter filter = CorsFilter.defaults();
        TestExchange ctx = new TestExchange("GET", "/api");

        filter.doFilter(ctx, e -> e.sendText(200, "ok"));

        assertEquals(200, ctx.status());
        assertEquals(null, ctx.responseHeader("Access-Control-Allow-Origin"),
            "wildcard CORS must not stamp a non-CORS request");
    }

    @Test
    void mergesOriginIntoExistingVaryHeader() throws Exception {
        CorsFilter filter = new CorsFilter(true, List.of("https://example.com"),
            List.of("GET"), List.of(), List.of(), null, false);
        TestExchange ctx = new TestExchange("GET", "/api")
            .requestHeader("Origin", "https://example.com");
        ctx.setHeader("Vary", "Accept");
        filter.doFilter(ctx, e -> e.sendText(200, "ok"));
        assertEquals("Accept, Origin", ctx.responseHeader("Vary"));
    }
    @Test
    void explicitAllowListAddsVaryEvenWhenOriginIsAbsentOrRejected() throws Exception {
        CorsFilter filter = new CorsFilter(true, List.of("https://allowed.example"),
            List.of("GET"), List.of(), List.of(), null, false);

        TestExchange noOrigin = new TestExchange("GET", "/api");
        filter.doFilter(noOrigin, e -> e.sendText(200, "ok"));
        assertEquals("Origin", noOrigin.responseHeader("Vary"));

        TestExchange rejected = new TestExchange("OPTIONS", "/api")
            .requestHeader("Origin", "https://denied.example")
            .requestHeader("Access-Control-Request-Method", "GET");
        filter.doFilter(rejected, e -> e.sendText(200, "ok"));
        assertEquals(403, rejected.status());
        assertEquals("Origin", rejected.responseHeader("Vary"));
    }

}
