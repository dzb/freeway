package com.jujin.freeway.commons.logging;

import org.slf4j.ILoggerFactory;
import org.slf4j.IMarkerFactory;
import org.slf4j.helpers.BasicMarkerFactory;
import org.slf4j.spi.MDCAdapter;
import org.slf4j.spi.SLF4JServiceProvider;

/**
 * SLF4J service provider backed by {@code java.util.logging}.
 *
 * <p>Registered <em>unconditionally</em> via
 * {@code META-INF/services/org.slf4j.spi.SLF4JServiceProvider}, so SLF4J's
 * {@code ServiceLoader} always sees it. When startup bootstraps the SLF4J
 * provider ({@link LogBootstrap#ensureProvider()}, invoked from
 * {@code FreewayApp}/{@code Freeway}), the default {@code freeway} setting
 * pins this JUL provider even when Logback/Log4j is on the classpath; the
 * {@code auto} setting selects an external provider first with JUL as
 * fallback. SLF4J picks the provider before any provider code runs.
 *
 * <p>JUL enhancement (formatters, file logging) is handled separately by
 * {@link JULEnhancer}, which is activated when the JUL provider is selected.
 */
public final class JULLoggerServiceProvider implements SLF4JServiceProvider {

    private ILoggerFactory loggerFactory;
    private IMarkerFactory markerFactory;
    private MDCAdapter mdcAdapter;

    @Override
    public ILoggerFactory getLoggerFactory() {
        return loggerFactory;
    }

    @Override
    public IMarkerFactory getMarkerFactory() {
        return markerFactory;
    }

    @Override
    public MDCAdapter getMDCAdapter() {
        return mdcAdapter;
    }

    /**
     * Sentinel for "any 2.0 API" — SLF4J's own check is only
     * {@code requested.startsWith("2.0")}; the value must NOT track the
     * pom's slf4j version. Matches the reference implementation
     * ({@code NOP_FallbackServiceProvider}, which uses {@code 2.0.99} and
     * changes it only with major releases).
     */
    @Override
    public String getRequestedApiVersion() {
        return "2.0.99";
    }

    @Override
    public void initialize() {
        loggerFactory = new JULLoggerFactory();
        markerFactory = new BasicMarkerFactory();
        mdcAdapter = new JULMDCAdapter();
        // Ensure JUL enhancements are active regardless of when SLF4J
        // initializes — guards against LoggerFactory.getLogger() being
        // called before Freeway's own bootstrap runs.
        JULEnhancer.configure();
    }
}
