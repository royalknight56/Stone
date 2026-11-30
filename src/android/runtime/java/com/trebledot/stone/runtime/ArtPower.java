package com.trebledot.stone.runtime;

import android.os.IBinder;
import android.os.PowerManager;
import android.os.WorkSource;
import java.lang.reflect.Method;

/** Power state for a session without a host sleep inhibitor. */
final class ArtPower {
    private final ArtPackage apk;
    private final boolean permission;
    private final boolean hasBatterySaver;
    private final boolean batterySaver;

    ArtPower(ArtPackage apk, int batterySaver) {
        this.apk = apk;
        hasBatterySaver = batterySaver == 0 || batterySaver == 1;
        this.batterySaver = batterySaver == 1;
        permission = apk.packageInfo.requestedPermissions != null
            && java.util.Arrays.asList(apk.packageInfo.requestedPermissions).contains("android.permission.WAKE_LOCK");
    }

    private void attribution(WorkSource source) throws ReflectiveOperationException {
        if (source != null && !(Boolean) WorkSource.class.getMethod("isEmpty").invoke(source))
            throw new SecurityException("Cross-UID wake lock attribution is unavailable");
    }
    private void ownPermission() {
        if (!permission) throw new SecurityException("Application must declare android.permission.WAKE_LOCK");
    }
    synchronized Object call(Object instance, Method method, Object[] args) throws ReflectiveOperationException {
        switch (method.getName()) {
            case "acquireWakeLock":
            case "acquireWakeLockAsync":
            case "acquireWakeLockWithUid": {
                ownPermission();
                if (!apk.applicationInfo.packageName.equals(args[3])) throw new SecurityException("Wake lock package mismatch");
                if ((Integer) args[1] != PowerManager.PARTIAL_WAKE_LOCK)
                    throw new IllegalArgumentException("Only partial wake locks are supported");
                if (method.getName().equals("acquireWakeLockWithUid")) {
                    if ((Integer) args[4] != apk.applicationInfo.uid) throw new SecurityException("Wake lock UID mismatch");
                } else attribution((WorkSource) args[4]);
                IBinder token = (IBinder) args[0];
                if (token == null) throw new IllegalArgumentException("Wake lock token is required");
                throw new UnsupportedOperationException("Host sleep inhibition is unavailable");
            }
            case "releaseWakeLock":
            case "releaseWakeLockAsync": ownPermission(); return null;
            case "updateWakeLockWorkSource": ownPermission(); attribution((WorkSource) args[1]); return null;
            case "updateWakeLockCallback": ownPermission(); throw new IllegalArgumentException("Wake lock is not held");
            case "isWakeLockLevelSupported":
            case "isWakeLockLevelSupportedWithDisplayId": return false;
            case "isPowerSaveMode": return batterySaver;
            case "isBatterySaverSupported": return hasBatterySaver;
            // Stone does not apply Android Doze or individual BatterySaverPolicy restrictions.
            case "areAutoPowerSaveModesEnabled":
            case "isDeviceIdleMode":
            case "isLightDeviceIdleMode":
            case "isLowPowerStandbySupported":
            case "isLowPowerStandbyEnabled": return false;
            case "isExemptFromLowPowerStandby": return true;
            case "getPowerSaveState": {
                Class<?> builder = Class.forName("android.os.PowerSaveState$Builder"); Object state = builder.getConstructor().newInstance();
                builder.getMethod("setGlobalBatterySaverEnabled", boolean.class).invoke(state, batterySaver);
                builder.getMethod("setBrightnessFactor", float.class).invoke(state, 1.0f);
                return builder.getMethod("build").invoke(state);
            }
            default: throw new UnsupportedOperationException("ART power service: " + method.getName());
        }
    }
}
