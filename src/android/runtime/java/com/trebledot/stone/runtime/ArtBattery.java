package com.trebledot.stone.runtime;

import android.content.Intent;
import android.content.res.Resources;
import android.os.BatteryManager;
import android.util.Log;
import java.lang.reflect.Method;

/** Android battery queries and broadcasts backed by host power status. */
final class ArtBattery {
    private static final int UNKNOWN = 255;
    private final Method setProperty = Class.forName("android.os.BatteryProperty").getMethod("setLong", long.class);
    private final State state;

    ArtBattery(ArtBroadcasts broadcasts, int[] snapshot) throws ReflectiveOperationException {
        int warning = Math.min(100, Math.max(config("config_criticalBatteryWarningLevel", 5), config("config_lowBatteryWarningLevel", 15)));
        State initial;
        try { initial = new State(snapshot, warning); }
        catch (IllegalArgumentException error) {
            Log.w("StoneBattery", "Cannot read initial host power status", error);
            initial = new State(new int[]{255, 255, 255, 255}, warning);
        }
        state = initial;
        broadcasts.publishSystem(state.intent(), true);
    }

    private static int config(String name, int fallback) {
        Resources resources = Resources.getSystem();
        int id = resources.getIdentifier(name, "integer", "android");
        return id == 0 ? fallback : resources.getInteger(id);
    }

    int jobConditions() {
        State current = state;
        return (current.charging() ? 1 : 0) | (Boolean.FALSE.equals(current.low) ? 2 : 0);
    }

    Object stats(Object instance, Method method, Object[] args) {
        switch (method.getName()) {
            case "isCharging": return state.charging();
            case "computeChargeTimeRemaining": return -1L; // No charging-time estimate is available.
            default: throw new UnsupportedOperationException("ART battery stats: " + method.getName());
        }
    }
    Object properties(Object instance, Method method, Object[] args) throws ReflectiveOperationException {
        switch (method.getName()) {
            case "getProperty": {
                State current = state;
                long value;
                switch ((Integer) args[0]) {
                    case BatteryManager.BATTERY_PROPERTY_CAPACITY:
                        if (current.level < 0) return -1;
                        value = current.level; break;
                    case BatteryManager.BATTERY_PROPERTY_STATUS: value = current.status; break;
                    default: return -1;
                }
                setProperty.invoke(args[1], value); return 0;
            }
            case "getPropertyString": return null;
            case "scheduleUpdate": return null; // The session uses its startup power snapshot.
            default: throw new UnsupportedOperationException("ART battery properties: " + method.getName());
        }
    }

    private static final class State {
        final int[] raw;
        final int ac, level, status;
        final boolean absent;
        final Boolean low;
        State(int[] values, int warning) {
            if (values == null || values.length != 4) throw new IllegalArgumentException("Invalid host power status");
            for (int value : values) if (value < 0 || value > 255) throw new IllegalArgumentException("Invalid host power field");
            raw = values.clone(); ac = raw[0] <= 1 ? raw[0] : UNKNOWN;
            absent = raw[1] != UNKNOWN && (raw[1] & 128) != 0;
            // A desktop without a battery is an always-supplied Android device.
            // Keep EXTRA_PRESENT=false while allowing charge/battery constraints.
            level = absent ? 100 : raw[2] <= 100 ? raw[2] : -1;
            status = raw[1] == UNKNOWN ? BatteryManager.BATTERY_STATUS_UNKNOWN
                : absent && ac == 1 || level == 100 && ac == 1 ? BatteryManager.BATTERY_STATUS_FULL
                : raw[1] != UNKNOWN && (raw[1] & 8) != 0 ? BatteryManager.BATTERY_STATUS_CHARGING
                : ac == 0 && !absent ? BatteryManager.BATTERY_STATUS_DISCHARGING
                : ac == 1 && !absent ? BatteryManager.BATTERY_STATUS_NOT_CHARGING : BatteryManager.BATTERY_STATUS_UNKNOWN;
            if (absent || ac == 1) low = false;
            else if (level < 0 || ac == UNKNOWN || status == BatteryManager.BATTERY_STATUS_UNKNOWN) low = null;
            else low = level <= warning;
        }
        boolean charging() { return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL; }
        Intent intent() {
            Intent result = new Intent(Intent.ACTION_BATTERY_CHANGED).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                .putExtra(BatteryManager.EXTRA_STATUS, status).putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
                .putExtra(BatteryManager.EXTRA_LEVEL, level).putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_PLUGGED, ac == 1 ? BatteryManager.BATTERY_PLUGGED_AC : 0);
            if (raw[1] != UNKNOWN) result.putExtra(BatteryManager.EXTRA_PRESENT, !absent);
            if (low != null) result.putExtra(BatteryManager.EXTRA_BATTERY_LOW, low.booleanValue());
            return result;
        }
    }
}
