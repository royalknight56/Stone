package com.trebledot.stone.runtime;

import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Device queries backed by the macOS session, with no guest hardware controllers. */
final class MacDeviceServices {
    private final Map<IBinder, IInterface> thermalListeners = new HashMap<>();
    private volatile Integer thermalStatus = androidThermalStatus(System.getenv("STONE_THERMAL_SNAPSHOT"));
    private Handler thermalCallbacks;
    private Method onThermalStatusChange;
    private volatile ApplicationDevices application;

    void install(Map<String, IBinder> services) throws ReflectiveOperationException {
        ArtAudio audio = new ArtAudio(() -> false);
        services.put(Context.AUDIO_SERVICE, ArtServices.service("android.media.IAudioService", (instance, method, arguments) -> {
            switch (method.getName()) {
                // With no system audio route, requests for optional UI feedback are silent.
                case "playSoundEffect":
                case "playSoundEffectVolume":
                case "unloadSoundEffects": return null;
                case "loadSoundEffects": return false;
                default: return audio.call(instance, method, arguments);
            }
        }));
        ArtMediaSessions.initialize();
        services.put(Context.MEDIA_SESSION_SERVICE, ArtServices.service("android.media.session.ISessionManager",
            (instance, method, arguments) -> bound().media.call(instance, method, arguments)));
        services.put(Context.WIFI_SERVICE, ArtServices.service("android.net.wifi.IWifiManager",
            (instance, method, arguments) -> bound().wifi.call(instance, method, arguments)));
        services.put(Context.POWER_SERVICE, ArtServices.service("android.os.IPowerManager",
            (instance, method, arguments) -> bound().power.call(instance, method, arguments)));
        services.put("deviceidle", ArtServices.service("android.os.IDeviceIdleController", (instance, method, arguments) -> {
            switch (method.getName()) {
                case "isPowerSaveWhitelistApp":
                case "isPowerSaveWhitelistExceptIdleApp": return bound().packageName.equals(arguments[0]);
                default: throw new UnsupportedOperationException("ART device idle service: " + method.getName());
            }
        }));
        thermalCallbacks = new Handler(Looper.getMainLooper());
        onThermalStatusChange = Class.forName("android.os.IThermalStatusListener").getMethod("onStatusChange", int.class);
        services.put("thermalservice", ArtServices.service("android.os.IThermalService", (instance, method, arguments) -> {
            switch (method.getName()) {
                case "getCurrentThermalStatus": return thermalStatus();
                case "getThermalHeadroom": return Float.NaN;
                case "getThermalHeadroomThresholds": return new float[0];
                case "registerThermalStatusListener": return registerThermalListener((IInterface) arguments[0]);
                case "unregisterThermalStatusListener": return unregisterThermalListener((IInterface) arguments[0]);
                case "registerThermalHeadroomListener":
                case "unregisterThermalHeadroomListener": return false;
                default: throw new UnsupportedOperationException("macOS thermal telemetry is unavailable: " + method.getName());
            }
        }));
        services.put("batterystats", ArtServices.service("com.android.internal.app.IBatteryStats",
            (instance, method, arguments) -> bound().battery.stats(instance, method, arguments)));
        services.put("batteryproperties", ArtServices.service("android.os.IBatteryPropertiesRegistrar",
            (instance, method, arguments) -> bound().battery.properties(instance, method, arguments)));
    }

    private static Integer androidThermalStatus(String snapshot) {
        if ("0".equals(snapshot)) return PowerManager.THERMAL_STATUS_NONE;
        if ("1".equals(snapshot)) return PowerManager.THERMAL_STATUS_LIGHT;
        if ("2".equals(snapshot)) return PowerManager.THERMAL_STATUS_SEVERE;
        if ("3".equals(snapshot)) return PowerManager.THERMAL_STATUS_CRITICAL;
        return null;
    }

    private int thermalStatus() {
        Integer status = thermalStatus;
        if (status == null) throw new UnsupportedOperationException("macOS thermal status is unavailable");
        return status;
    }

    private synchronized boolean registerThermalListener(IInterface listener) {
        if (thermalListeners.putIfAbsent(Objects.requireNonNull(listener).asBinder(), listener) != null) return false;
        if (thermalStatus != null) dispatchThermalStatus(listener, thermalStatus);
        return true;
    }

    private synchronized boolean unregisterThermalListener(IInterface listener) {
        return thermalListeners.remove(Objects.requireNonNull(listener).asBinder()) != null;
    }

    synchronized void updateThermalStatus(int hostStatus) {
        Integer status = androidThermalStatus(Integer.toString(hostStatus));
        if (status == null || status.equals(thermalStatus)) return;
        thermalStatus = status;
        for (IInterface listener : thermalListeners.values()) dispatchThermalStatus(listener, status);
    }

    private void dispatchThermalStatus(IInterface listener, int status) {
        thermalCallbacks.post(() -> {
            try {
                onThermalStatusChange.invoke(listener, status);
            } catch (ReflectiveOperationException failed) {
                Log.w("StoneThermal", "Thermal status callback failed", failed);
            }
        });
    }

    void bind(ArtPackage apk, ArtBroadcasts broadcasts) throws ReflectiveOperationException {
        application = new ApplicationDevices(apk, broadcasts, powerSnapshot(System.getenv("STONE_BATTERY_SNAPSHOT")));
    }

    int jobConditions() {
        ApplicationDevices devices = application;
        return devices == null ? 0 : devices.battery.jobConditions();
    }

    private ApplicationDevices bound() {
        ApplicationDevices devices = application;
        if (devices == null) throw new IllegalStateException("Application is not bound to device services");
        return devices;
    }

    private static int[] powerSnapshot(String value) {
        int[] unknown = {255, 255, 255, 255};
        if (value == null) return unknown;
        String[] fields = value.split(",", -1);
        if (fields.length != unknown.length) return unknown;
        int[] parsed = new int[fields.length];
        try {
            for (int i = 0; i < parsed.length; ++i) {
                parsed[i] = Integer.parseInt(fields[i]);
                if (parsed[i] < 0 || parsed[i] > 255) return unknown;
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            return unknown;
        }
    }

    private static final class ApplicationDevices {
        final String packageName;
        final ArtMediaSessions media;
        final ArtWifi wifi;
        final ArtPower power;
        final ArtBattery battery;

        ApplicationDevices(ArtPackage apk, ArtBroadcasts broadcasts, int[] powerState) throws ReflectiveOperationException {
            packageName = apk.applicationInfo.packageName;
            media = new ArtMediaSessions(apk, 0, () -> false);
            wifi = ArtWifi.withoutAdapter(apk, broadcasts);
            power = ArtPower.withoutSleepInhibitor(apk, powerState[3]);
            battery = ArtBattery.fromSnapshot(broadcasts, powerState);
        }
    }
}
