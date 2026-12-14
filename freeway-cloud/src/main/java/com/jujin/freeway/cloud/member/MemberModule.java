package com.jujin.freeway.cloud.member;
import com.jujin.freeway.http.HttpModule;

import com.jujin.freeway.cloud.CloudHookIds;
import com.jujin.freeway.cloud.CloudKeys;
import com.jujin.freeway.cloud.discovery.ServiceDeclaration;
import com.jujin.freeway.cloud.health.CloudHealthContributor;
import com.jujin.freeway.cloud.identity.HttpServiceDeclaration;
import com.jujin.freeway.commons.metrics.Metrics;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Builtin;
import com.jujin.freeway.ioc.annotation.Marker;
import com.jujin.freeway.ioc.symbol.KnownKeys;

/**
 * Service-membership lifecycle for any {@code ServiceRegistry} backend: collect
 * service declarations after the HTTP server starts, register them, renew,
 * publish readiness, and unregister during shutdown.
 *
 * <p>This module is deliberately backend-neutral. Install it with
 * {@code FleetModule} for dynamic Fleet discovery, with a third-party
 * adapter (for example Consul), or with a test fixture. Static discovery does not need it: fixed endpoints have no
 * membership lifecycle.</p>
 *
 * <p>The backend only supplies {@code ServiceRegistry}; readiness and drain
 * state belong to the membership lifecycle, not to the backend.</p>
 */
@Marker(Builtin.class)
public final class MemberModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        b.contribute(KnownKeys.class)
            .add(KnownKeys.of(ConfigKeys.class, CloudKeys.PREFIX,
                CloudKeys.APP_PREFIX))
            // HttpServiceDeclaration reads the shared application name and
            // node-identity keys; both tables live outside the bundle.
            .add(KnownKeys.of(CloudKeys.class, CloudKeys.PREFIX, CloudKeys.APP_PREFIX))
            .add(KnownKeys.of(HttpServiceDeclaration.ConfigKeys.class,
                CloudKeys.PREFIX, CloudKeys.APP_PREFIX));
        b.bind(MemberState.class)
            .to(container -> new MemberState(container.get(Metrics.class)));

        b.contribute(ServiceDeclaration.class)
            .add("freeway.cloud.declaration.http", new HttpServiceDeclaration());
        b.contribute(CloudHealthContributor.class)
            .addDeferred(MemberReadiness.class);

        b.contribute(RuntimeHook.class)
            .add(CloudHookIds.DISCOVERY, new BackendGuardHook())
            .beforeIfPresent(HttpModule.SERVER_HOOK);
        b.contribute(RuntimeHook.class)
            .addDeferred(
                CloudHookIds.MEMBER,
                container -> new MemberHook(container.get(MemberState.class)))
            .afterIfPresent(HttpModule.SERVER_HOOK);
    }

    /** Membership/runtime keys; the backend-specific Fleet keys live with Fleet. */
    public static final class ConfigKeys {
        private ConfigKeys() {}

        public static final String DISCOVERY_TYPE = "freeway.cloud.discovery.type";
        public static final String REGISTRY_TYPE = "freeway.cloud.registry.type";

        public static final String MEMBER_SHUTDOWN_DRAIN = "freeway.cloud.member.shutdown-drain";
        public static final String MEMBER_SHUTDOWN_DRAIN_AUTO = "auto";
        public static final java.time.Duration MEMBER_SHUTDOWN_DRAIN_DEFAULT =
            java.time.Duration.ZERO;
    }
}
