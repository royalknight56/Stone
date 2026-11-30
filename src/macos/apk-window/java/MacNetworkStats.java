package com.trebledot.stone.runtime;

import android.content.Context;
import android.net.TrafficStats;
import android.os.IBinder;
import java.util.Map;

/** Connects Android's TrafficStats client to the capabilities of a standalone APK session. */
final class MacNetworkStats {
    private MacNetworkStats() {}

    static void install(Map<String, IBinder> services) throws ReflectiveOperationException {
        String descriptor = "android.net.INetworkStatsService";
        Class<?> type = Class.forName(descriptor);
        Class<?> result = type.getMethod("getTotalStats").getReturnType();
        long unsupported = TrafficStats.UNSUPPORTED;
        // The APK launcher does not run netd's guest accounting. Host interface counters
        // include traffic from unrelated Mac applications and cannot stand in for it.
        Object noCounters = result.getConstructor(long.class, long.class, long.class, long.class)
            .newInstance(unsupported, unsupported, unsupported, unsupported);
        Class<?> config = type.getMethod("getRateLimitCacheConfig").getReturnType();
        Object noCache = config.getConstructor(boolean.class, int.class, int.class).newInstance(false, 0, 0);
        services.put("netstats", ArtServices.service(descriptor, (instance, call, args) -> {
            switch (call.getName()) {
                case "getTotalStats":
                case "getIfaceStats":
                case "getUidStats": return noCounters;
                case "getMobileIfaces": return new String[0];
                case "getRateLimitCacheConfig": return noCache;
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
    }

    static void initialize(Context context) throws ReflectiveOperationException {
        // Stock ActivityThread initializes TrafficStats during application binding.
        TrafficStats.class.getMethod("init", Context.class).invoke(null, context);
    }
}
