package com.trebledot.stone.runtime;

import android.content.Intent;
import android.os.Binder;
import android.os.IInterface;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;

/** In-process Android framework service endpoints. */
final class ArtServices {
    static ArtBroadcasts broadcasts;
    static ArtServiceHost serviceHost;
    static ArtNotifications notifications;
    static ArtIntents pendingIntents;
    static ArtJobs jobs;
    static final ArtActivities activities = new ArtActivities();
    static final ArtWindowSession windows = new ArtWindowSession();
    private ArtServices() {}

    static Intent resolvedIntent(Intent intent, String type) {
        return intent == null || type == null || type.equals(intent.getType()) ? intent : new Intent(intent).setDataAndType(intent.getData(),type);
    }

    static Binder appWidgetService() throws ReflectiveOperationException {
        return service("com.android.internal.appwidget.IAppWidgetService", (instance, method, arguments) -> {
            // Stone has no Android widget host or bound widget instances.
            switch (method.getName()) {
                case "getMaxBitmapMemory": return 0;
                case "notifyProviderInheritance": return null;
                case "getAppWidgetIds": return new int[0];
                case "getInstalledProvidersForProfile":
                    return method.getReturnType().getConstructor(List.class).newInstance(Collections.emptyList());
                case "isBoundWidgetPackage":
                case "isRequestPinAppWidgetSupported":
                case "requestPinAppWidget": return false;
                default: throw new UnsupportedOperationException("ART app widget service: " + method.getName());
            }
        });
    }

    static Binder service(String descriptor, InvocationHandler handler) throws ReflectiveOperationException {
        Binder binder = new Binder();
        Class<?> type = Class.forName(descriptor);
        IInterface service = (IInterface) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (instance, method, arguments) -> {
                switch (method.getName()) {
                    case "asBinder": return binder;
                    case "toString": return "Stone local " + descriptor;
                    case "hashCode": return System.identityHashCode(instance);
                    case "equals": return instance == arguments[0];
                    default:
                        try { return handler.invoke(instance, method, arguments); }
                        catch(Throwable error) {
                            if(Boolean.getBoolean("stone.diagnostics"))
                                android.util.Log.e("StoneBinder",descriptor+"."+method.getName(),error);
                            throw error;
                        }
                }
            });
        binder.attachInterface(service, descriptor);
        return binder;
    }

}
