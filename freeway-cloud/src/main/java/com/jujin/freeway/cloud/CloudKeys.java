package com.jujin.freeway.cloud;

/**
 * The shared cloud namespaces and application identity keys. Kept separate
 * from the bundle so a feature module can declare its vocabulary without
 * depending on {@link CloudModule}.
 */
public final class CloudKeys {
    private CloudKeys() {}

    public static final String PREFIX = "freeway.cloud";
    public static final String APP_PREFIX = "freeway.app";

    /** Service-name fallback used by membership and the event mesh. */
    public static final String APP_NAME = "freeway.app.name";
    /** Value used when no member service-id and no app name are set. */
    public static final String APP_NAME_DEFAULT = "freeway-app";
}
