package com.trebledot.stone.runtime;

import android.content.ComponentName;
import android.os.IBinder;
import android.os.IInterface;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;

/** Package-local ActivityManager capabilities for the lifetime of a Mac APK window. */
final class MacActivityServices {
    private static final int USER = 0;

    private MacActivityServices() {}

    static void install(ArtPackage apk, ClassLoader loader) throws ReflectiveOperationException {
        ArtServices.serviceHost = ArtServiceHost.forPlatformImage(apk, USER);
        ArtServices.pendingIntents = ArtIntents.localOnly(apk, USER, ArtServices.broadcasts, loader, ArtServices.serviceHost);
    }

    static Object call(Object instance, Method method, Object[] args) throws ReflectiveOperationException {
        if (method.getName().equals("stopServiceToken") && MacIsolatedServiceProcess.requested())
            return MacIsolatedServiceProcess.stopServiceToken((ComponentName) args[0], (IBinder) args[1], (int) args[2]);
        switch (method.getName()) {
            case "getHistoricalProcessExitReasons":
                // This host has no persistent Android process-exit history.
                return method.getReturnType().getConstructor(List.class).newInstance(Collections.emptyList());
            case "getIntentSenderWithFeature": return ArtServices.pendingIntents.create(args);
            case "cancelIntentSender": ArtServices.pendingIntents.cancel((IInterface) args[0]); return null;
            case "sendIntentSender": return ArtServices.pendingIntents.send(args);
            case "getInfoForIntentSender": return ArtServices.pendingIntents.info((IInterface) args[0]);
            case "startService":
            case "stopService":
            case "stopServiceToken":
            case "bindServiceInstance":
            case "unbindService":
            case "publishService":
            case "unbindFinished":
            case "serviceDoneExecuting":
            case "setServiceForeground":
            case "getForegroundServiceType":
            case "getServices": return ArtServices.serviceHost.call(instance, method, args);
            default: throw new UnsupportedOperationException(method.toString());
        }
    }
}
