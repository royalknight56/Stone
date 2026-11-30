package com.trebledot.stone.runtime;

import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.LocaleList;
import android.view.textservice.SpellCheckerInfo;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/** User-facing framework services for the single APK in a macOS window. */
final class MacUserServices {
    private static final int USER = 0;
    private volatile ArtPackage application;
    private ArtClipboard clipboard;

    void install(Map<String, IBinder> services) throws ReflectiveOperationException {
        services.put(Context.CLIPBOARD_SERVICE, ArtServices.service("android.content.IClipboard", (instance, method, args) -> {
            callingApplication();
            return clipboard.call(instance, method, args);
        }));
        services.put(Context.LOCATION_SERVICE, ArtServices.service("android.location.ILocationManager", ArtLocation::call));
        services.put(Context.LOCALE_SERVICE, ArtServices.service("android.app.ILocaleManager", this::locale));
        services.put(Context.SHORTCUT_SERVICE, ArtServices.service("android.content.pm.IShortcutService", this::shortcut));
        services.put("uri_grants", ArtServices.service("android.app.IUriGrantsManager", this::uriGrants));
        services.put(Context.TEXT_SERVICES_MANAGER_SERVICE,
            ArtServices.service("com.android.internal.textservice.ITextServicesManager", MacUserServices::textServices));
    }

    void bind(ArtPackage value) {
        clipboard = ArtClipboard.localOnly(value.applicationInfo.packageName, USER);
        ArtConfiguration.attachWindow(value);
        application = value;
    }

    ArtClipboard localClipboard() { return clipboard; }

    private ArtPackage callingApplication() {
        ArtPackage current = application;
        if (current == null) throw new IllegalStateException("Application is not bound");
        if (Binder.getCallingUid() != current.applicationInfo.uid)
            throw new SecurityException("Service access is restricted to the current application");
        return current;
    }

    private static void requireUser(Object user) {
        if ((int) user != USER) throw new SecurityException("Unknown Android user");
    }

    private static void requirePackage(ArtPackage application, Object name) {
        if (!application.applicationInfo.packageName.equals(name))
            throw new SecurityException("Service access is restricted to the current package");
    }

    private Object locale(Object instance, Method method, Object[] args) {
        ArtPackage current = callingApplication();
        String name = method.getName();
        if (name.equals("getSystemLocales")) return ArtConfiguration.systemLocales();
        requirePackage(current, args[0]);
        requireUser(args[1]);
        switch (name) {
            case "getApplicationLocales": return ArtConfiguration.applicationLocales();
            case "setApplicationLocales":
                ArtConfiguration.setApplicationLocales((LocaleList) args[2]);
                return null;
            case "getOverrideLocaleConfig": return null;
            default: throw new UnsupportedOperationException(method.toString());
        }
    }

    private Object shortcut(Object instance, Method method, Object[] args) throws ReflectiveOperationException {
        ArtPackage current = callingApplication();
        String name = method.getName();
        if (name.equals("isRequestPinItemSupported")) {
            requireUser(args[0]);
            return false;
        }
        if (args == null || args.length < 2 || !(args[0] instanceof String))
            throw new UnsupportedOperationException(method.toString());
        requirePackage(current, args[0]);
        requireUser(args[args.length - 1]);
        // A standalone window has no Android launcher to publish shortcuts to.
        switch (name) {
            case "getShortcuts": return emptySlice(method);
            case "getMaxShortcutCountPerActivity":
            case "getRemainingCallCount":
            case "getIconMaxDimensions": return 0;
            case "getRateLimitResetTime": return 0L;
            case "requestPinShortcut": return false;
            case "createShortcutResultIntent": return null;
            default: throw new UnsupportedOperationException(method.toString());
        }
    }

    private Object uriGrants(Object instance, Method method, Object[] args) throws ReflectiveOperationException {
        ArtPackage current = callingApplication();
        switch (method.getName()) {
            case "getUriPermissions":
                requirePackage(current, args[0]);
                return emptySlice(method);
            case "takePersistableUriPermission":
            case "releasePersistableUriPermission":
                requireUser(args[3]);
                int mode = (int) args[1];
                int allowed = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                if ((mode & ~allowed) != 0) throw new IllegalArgumentException("Invalid URI access mode");
                throw new SecurityException("No persistable URI permission grants exist for this application");
            case "getGrantedUriPermissions":
            case "clearGrantedUriPermissions":
            case "grantUriPermissionFromOwner":
                throw new SecurityException("Privileged URI grants are unavailable to applications");
            default: throw new UnsupportedOperationException(method.toString());
        }
    }

    private static Object textServices(Object instance, Method method, Object[] args) {
        requireUser(args[0]);
        switch (method.getName()) {
            case "getCurrentSpellChecker":
            case "getCurrentSpellCheckerSubtype": return null;
            case "getEnabledSpellCheckers": return new SpellCheckerInfo[0];
            case "isSpellCheckerEnabled": return false;
            default: throw new UnsupportedOperationException(method.toString());
        }
    }

    private static Object emptySlice(Method method) throws ReflectiveOperationException {
        return method.getReturnType().getConstructor(List.class).newInstance(List.of());
    }
}
