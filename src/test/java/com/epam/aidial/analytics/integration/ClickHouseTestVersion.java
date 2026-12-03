package com.epam.aidial.analytics.integration;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The ClickHouse server version the integration tests run against, held apart from {@link ClickHouseContainerSupport}
 * so that reading it starts no container: the multi-replica tests read it for their own cluster, and initializing
 * {@code ClickHouseContainerSupport} would also boot its single server for the rest of the JVM.
 */
final class ClickHouseTestVersion {

    /**
     * {@code CLICKHOUSE_TEST_VERSION}, or 26.8, the newest verified. Set it to check the supported range (26.3 LTS and up)
     * without editing the suite.
     */
    static final String VERSION = System.getenv().getOrDefault("CLICKHOUSE_TEST_VERSION", "26.8");

    /**
     * Whether Keeper has the fsync throttle {@code clickhouse/keeper-no-fsync-throttle.xml} lifts. Measured: 26.8 has it,
     * while 26.3 and 25.x refuse the setting as unknown and do not start. The versions between were not run, so they go
     * without it.
     */
    static final boolean KEEPER_FSYNC_THROTTLE = atLeast(26, 8);

    /** The classpath resource that lifts Keeper's fsync throttle, merged only when {@link #KEEPER_FSYNC_THROTTLE}. */
    static final String NO_FSYNC_THROTTLE = "clickhouse/keeper-no-fsync-throttle.xml";

    private ClickHouseTestVersion() {
    }

    /** Whether {@link #VERSION} is {@code major.minor} or newer; a tag that names no version, like {@code latest}, is. */
    private static boolean atLeast(int major, int minor) {
        final Matcher version = Pattern.compile("(\\d+)\\.(\\d+).*").matcher(VERSION);
        if (!version.matches()) {
            return true;
        }
        final int found = Integer.parseInt(version.group(1));
        return found > major || found == major && Integer.parseInt(version.group(2)) >= minor;
    }
}
