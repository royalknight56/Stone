package com.trebledot.stone.runtime;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.app.UiModeManager;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;

/** Android Activity stack hosted by the macOS software window. */
public final class ApkWindow {
    private static final int WIDTH = 380;
    private static final int HEIGHT = 760;
    private static final String APK = "/data/local/tmp/application.apk";
    private static final int INSERT_TEXT = -1;
    private static final int DELETE_TEXT = -2;
    private static final int SELECT_ALL = -3;
    private static final int ENTER = -4;
    private static final int COPY = -5;
    private static final int THERMAL_STATUS = -6;
    private static final int MAX_TEXT_BYTES = 65536;
    private static final int PERMISSION_REQUEST_STATE_GRANTED = 0;
    private static final int PERMISSION_REQUEST_STATE_UNREQUESTABLE = 2;
    private static Object parsedPackage;
    private static ApplicationInfo installedApplication;
    private static ArtPackage installedManifest;
    private static ImageWebView imageWebView;
    private static MacIsolatedServices isolatedServices;
    private static final Set<String> grantedPermissions = new java.util.HashSet<>();
    private static final MacUserServices userServices = new MacUserServices();
    private static final MacDeviceServices deviceServices = new MacDeviceServices();
    private static final MacApplicationServices applicationServices = new MacApplicationServices();
    private static MacAlarms alarms;

    private final DataOutputStream output;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArtApplication running;
    private Activity activity;
    private View decor;
    private ArtViewRoot root;
    private Bitmap lastFrame;
    private final Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
    private final Canvas canvas = new Canvas(bitmap);
    private long downTime;

    private ApkWindow(DataOutputStream output) throws Exception {
        this.output = output;
        running = loadApplication();
        running.startActivity();
    }

    private static void main(int frameFd) throws Exception {
        // This host supplies its own ActivityThread entry point. Run the same
        // per-process module initialization as Android, including on hosts
        // where optional hardware services such as telephony are absent.
        method(Class.forName("android.app.ActivityThread"), "initializeMainlineModules").invoke(null);
        Looper.prepareMainLooper();
        installServices();
        installWindowGeometry();
        if (MacIsolatedServiceProcess.requested()) {
            MacIsolatedServiceProcess.runChild();
            return;
        }
        DataOutputStream output = new DataOutputStream(
            new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.adoptFd(frameFd)));
        configureSoftwareAllocator();
        installSoftwareVsync();
        System.err.println("Stone ART initialized Android framework");
        ApkWindow window = new ApkWindow(output);
        window.frame();
        Thread input = new Thread(window::readInput, "Stone window input");
        input.setDaemon(true);
        input.start();
        Looper.loop();
    }

    private static void configureSoftwareAllocator() throws ReflectiveOperationException {
        // Software windows do not need ViewRootImpl to prewarm a hardware buffer allocator.
        String flagsPackage = "com.android.graphics.hwui.flags.";
        Class<?> flags = Class.forName(flagsPackage + "Flags");
        Field flagsImpl = field(flags, "FEATURE_FLAGS");
        Object defaults = flagsImpl.get(null);
        String preinit = (String) flags.getField("FLAG_EARLY_PREINIT_BUFFER_ALLOCATOR").get(null);
        BiPredicate<String, Predicate<Object>> read =
            (name, fallback) -> !preinit.equals(name) && fallback.test(defaults);
        Object softwareFlags = Class.forName(flagsPackage + "CustomFeatureFlags")
            .getConstructor(BiPredicate.class).newInstance(read);
        flagsImpl.set(null, softwareFlags);
    }

    private static void installWindowGeometry() throws ReflectiveOperationException {
        android.content.res.Resources resources = android.content.res.Resources.getSystem();
        android.content.res.Configuration config = new android.content.res.Configuration(resources.getConfiguration());
        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
        metrics.setTo(resources.getDisplayMetrics());
        ArtConfiguration.setWindowGeometry(config, metrics, WIDTH, HEIGHT, false);
        Class<?> type = Class.forName("android.app.ResourcesManager");
        type.getMethod("applyConfigurationToResources", android.content.res.Configuration.class,
            Class.forName("android.content.res.CompatibilityInfo"))
            .invoke(type.getMethod("getInstance").invoke(null), config, null);
        resources.updateConfiguration(config, metrics);
    }

    private static Object attachToDisplayArea(Class<?> resultType, IInterface caller, IBinder token, int displayId)
            throws ReflectiveOperationException {
        java.util.Objects.requireNonNull(caller, "application thread");
        java.util.Objects.requireNonNull(token, "window context token");
        if (displayId != Display.DEFAULT_DISPLAY) return null;
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
        if (thread == null) return null;
        IInterface local = (IInterface) activityThread.getMethod("getApplicationThread").invoke(thread);
        if (local.asBinder() != caller.asBinder()) return null;
        // The Mac window is one fixed display area. WindowTokenClient applies this snapshot locally.
        Configuration configuration = new Configuration(android.content.res.Resources.getSystem().getConfiguration());
        return resultType.getConstructor(Configuration.class, int.class).newInstance(configuration, displayId);
    }

    private static SoftwareFrameClock softwareFrameClock;
    private static native Object createSoftwareFrameReceiver();

    // The stock framework requests fresh timelines here when a frame or its
    // commit callbacks run too late for the timelines that were delivered.
    private static Object latestSoftwareFrameTimelines() throws ReflectiveOperationException {
        return softwareFrameClock.timelines(System.nanoTime());
    }

    private static void installSoftwareVsync() throws ReflectiveOperationException {
        Choreographer choreographer = Choreographer.getInstance();
        Handler scheduler = (Handler) field(Choreographer.class, "mHandler").get(choreographer);
        int frameMessage = field(Choreographer.class, "MSG_DO_FRAME").getInt(null);
        softwareFrameClock = new SoftwareFrameClock();
        Field receiver = field(Choreographer.class, "mDisplayEventReceiver");
        if (receiver.get(choreographer) == null) receiver.set(choreographer, createSoftwareFrameReceiver());
        Method doFrame = method(Choreographer.class, "doFrame", long.class, int.class, softwareFrameClock.dataType);
        Handler.Callback frames = message -> {
            if (message.what != frameMessage) return false;
            try {
                long now = System.nanoTime();
                doFrame.invoke(choreographer, now, 0, softwareFrameClock.timelines(now));
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Could not dispatch Android software frame timing", error);
            }
            return true;
        };
        field(Handler.class, "mCallback").set(scheduler, frames);
    }

    private static final class SoftwareFrameClock {
        private static final long INTERVAL = 1_000_000_000L / 60;
        final Class<?> dataType = Class.forName("android.view.DisplayEventReceiver$VsyncEventData");
        private final Constructor<?> create = dataType.getDeclaredConstructor();
        private final Field interval = field(dataType, "frameInterval");
        private final Field choices = field(dataType, "frameTimelines");
        private final Field count = field(dataType, "frameTimelinesLength");
        private final Class<?> timelineType = choices.getType().getComponentType();
        private final Field deadline = field(timelineType, "deadline");
        private final Field presentation = field(timelineType, "expectedPresentationTime");

        SoftwareFrameClock() throws ReflectiveOperationException {
            create.setAccessible(true);
        }

        Object timelines(long now) throws ReflectiveOperationException {
            Object data = create.newInstance();
            interval.setLong(data, INTERVAL);
            Object[] entries = (Object[]) choices.get(data);
            count.setInt(data, entries.length);
            for (int i = 0; i < entries.length; i++) {
                long next = now + INTERVAL * (i + 1);
                deadline.setLong(entries[i], next);
                presentation.setLong(entries[i], next);
            }
            return data;
        }
    }

    private static void installServices() throws ReflectiveOperationException {
        Map<String, IBinder> services = new HashMap<>();
        userServices.install(services);
        deviceServices.install(services);
        applicationServices.install(services);
        alarms = new MacAlarms();
        services.put(Context.ALARM_SERVICE, ArtServices.service("android.app.IAlarmManager", alarms::call));
        services.put(Context.JOB_SCHEDULER_SERVICE, ArtServices.service("android.app.job.IJobScheduler", (instance, call, args) -> {
            if (ArtServices.jobs == null) throw new IllegalStateException("Application is not bound");
            return ArtServices.jobs.call(instance, call, args);
        }));
        services.put(Context.APPWIDGET_SERVICE, ArtServices.appWidgetService());
        services.put(Context.NOTIFICATION_SERVICE, service("android.app.INotificationManager", (instance, call, args) -> {
            if (ArtServices.notifications == null) throw new IllegalStateException("Application is not bound");
            return ArtServices.notifications.call(instance, call, args);
        }));
        ArtContentObservers content = new ArtContentObservers(0);
        services.put("content", service("android.content.IContentService", content::call));
        services.put("uimode", service("android.app.IUiModeManager", (instance, call, args) -> {
            Configuration config = android.content.res.Resources.getSystem().getConfiguration();
            switch (call.getName()) {
                case "getCurrentModeType": {
                    int type = config.uiMode & Configuration.UI_MODE_TYPE_MASK;
                    return type == Configuration.UI_MODE_TYPE_UNDEFINED ? Configuration.UI_MODE_TYPE_NORMAL : type;
                }
                case "getNightMode":
                    return (config.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                        ? UiModeManager.MODE_NIGHT_YES : UiModeManager.MODE_NIGHT_NO;
                case "getContrast": return 0.0f;
                case "getForceInvertState":
                case "getForceInvertOverrideState": return 0; // FORCE_INVERT_TYPE_OFF
                case "addCallback":
                case "removeCallback": return null; // The fixed host configuration has no change events.
                case "isUiModeLocked":
                case "isNightModeLocked": return true;
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
        ArtConnectivity connectivity = new ArtConnectivity(ApkWindow::networkState);
        services.put("connectivity", service("android.net.IConnectivityManager", (instance, call, args) -> {
            if (call.getName().equals("getNetworkInfoForUid"))
                return connectivity.networkInfoForUid((android.net.Network) args[0], (int) args[1]);
            return connectivity.call(instance, call, args);
        }));
        MacNetworkStats.install(services);
        Class<?> displayType = Class.forName("android.view.DisplayInfo");
        Object display = displayType.getConstructor().newInstance();
        set(display, "displayId", Display.DEFAULT_DISPLAY);
        set(display, "name", "Stone macOS window");
        set(display, "uniqueId", "stone:macos:primary");
        for (String name : new String[]{"appWidth", "logicalWidth", "smallestNominalAppWidth", "largestNominalAppWidth"}) {
            set(display, name, WIDTH);
        }
        for (String name : new String[]{"appHeight", "logicalHeight", "smallestNominalAppHeight", "largestNominalAppHeight"}) {
            set(display, name, HEIGHT);
        }
        set(display, "logicalDensityDpi", 160);
        set(display, "physicalXDpi", 160.0f);
        set(display, "physicalYDpi", 160.0f);
        set(display, "state", Display.STATE_ON);
        set(display, "flags", field(Display.class, "FLAG_TOUCH_FEEDBACK_DISABLED").getInt(null));
        set(display, "modeId", 1);
        set(display, "defaultModeId", 1);
        set(display, "renderFrameRate", 60.0f);
        Constructor<Display.Mode> mode = Display.Mode.class.getDeclaredConstructor(int.class, int.class, int.class, float.class);
        mode.setAccessible(true);
        set(display, "supportedModes", new Display.Mode[]{mode.newInstance(1, WIDTH, HEIGHT, 60.0f)});
        set(display, "supportedColorModes", new int[]{0});
        Constructor<?> overlay = Class.forName("android.hardware.OverlayProperties").getDeclaredConstructor(long.class);
        overlay.setAccessible(true);
        Object overlaySupport = overlay.newInstance(0L);
        services.put("display", service("android.hardware.display.IDisplayManager", (instance, call, args) -> {
            switch (call.getName()) {
                case "getDisplayInfo": return (int) args[0] == Display.DEFAULT_DISPLAY ? display : null;
                case "getDisplayIds": return new int[]{Display.DEFAULT_DISPLAY};
                case "getPreferredWideGamutColorSpaceId": return 0;
                case "getOverlaySupport": return overlaySupport;
                case "registerCallbackWithEventMask": return null;
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
        String windowSessionType = "android.view.IWindowSession";
        IBinder windowSession = service(windowSessionType, ArtServices.windows::call);
        services.put("window", service("android.view.IWindowManager", (instance, call, args) -> {
            switch (call.getName()) {
                case "getCurrentAnimatorScale": return 0.0f;
                case "openSession": return windowSession.queryLocalInterface(windowSessionType);
                case "hasNavigationBar": return false;
                case "attachWindowContextToDisplayArea":
                    return attachToDisplayArea(call.getReturnType(), (IInterface) args[0], (IBinder) args[1], (int) args[3]);
                case "detachWindowContext":
                    java.util.Objects.requireNonNull(args[0], "window context token");
                    return null; // No server-side display area or listener was allocated.
                case "getWindowInsets":
                    if ((int) args[0] != Display.DEFAULT_DISPLAY)
                        throw new android.view.WindowManager.InvalidDisplayException("Unknown display " + args[0]);
                    android.graphics.Rect bounds = new android.graphics.Rect(0, 0, WIDTH, HEIGHT);
                    args[2].getClass().getMethod("setDisplayFrame", android.graphics.Rect.class).invoke(args[2], bounds);
                    return false; // AppKit owns the window chrome, outside Android's display.
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
        services.put("input", service("android.hardware.input.IInputManager", (instance, call, args) -> {
            switch (call.getName()) {
                case "getVelocityTrackerStrategy": return null;
                case "registerInputDevicesChangedListener": return null;
                case "getInputDeviceIds": return new int[0];
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
        Class<?> inputBindResult = Class.forName("com.android.internal.inputmethod.InputBindResult");
        Object noIme = inputBindResult.getField("NO_IME").get(null);
        Method onStartInputResult = Class.forName("com.android.internal.inputmethod.IInputMethodClient")
            .getMethod("onStartInputResult", inputBindResult, int.class);
        Set<IBinder> inputClients = ConcurrentHashMap.newKeySet();
        services.put("input_method", service("com.android.internal.view.IInputMethodManager", (instance, call, args) -> {
            switch (call.getName()) {
                case "addClient":
                    inputClients.add(((IInterface) args[0]).asBinder());
                    return null;
                case "getImeTrackerService": return null;
                case "startInputOrWindowGainedFocus": return noIme;
                case "startInputOrWindowGainedFocusAsync":
                    IInterface client = (IInterface) args[1];
                    if ((int) args[10] != 0 || !inputClients.contains(client.asBinder())) {
                        throw new SecurityException("Unknown input method client or user");
                    }
                    onStartInputResult.invoke(client, noIme, args[13]);
                    return null;
                // AppKit supplies the input method. There are no installed Android IME packages.
                case "getInputMethodList":
                case "getEnabledInputMethodList":
                case "getInputMethodListLegacy":
                case "getEnabledInputMethodListLegacy":
                    if ((int) args[0] != 0) throw new SecurityException("Unknown input method user");
                    return call.getReturnType() == List.class ? List.of() : call.getReturnType().getMethod("empty").invoke(null);
                case "showSoftInput":
                case "hideSoftInput": return false;
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
        services.put("permissionmgr", service("android.permission.IPermissionManager", (instance, call, args) -> {
            switch (call.getName()) {
                case "getSplitPermissions": return List.of();
                case "getPermissionRequestState":
                    return installedApplication != null && installedApplication.packageName.equals(args[0])
                        && permissionGranted((String) args[1], (int) args[2])
                        ? PERMISSION_REQUEST_STATE_GRANTED : PERMISSION_REQUEST_STATE_UNREQUESTABLE;
                case "shouldShowRequestPermissionRationale": return false;
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
        services.put("package", service("android.content.pm.IPackageManager", (instance, call, args) -> {
            switch (call.getName()) {
                case "hasSystemFeature": return PackageManager.FEATURE_WEBVIEW.equals(args[0]) && imageWebView != null;
                case "getPermissionControllerPackageName": return installedApplication.packageName;
                case "isInstantApp": return false; // Stone loads full APK packages.
                case "getSystemAvailableFeatures": {
                    android.content.pm.FeatureInfo webView = new android.content.pm.FeatureInfo();
                    webView.name = PackageManager.FEATURE_WEBVIEW;
                    return call.getReturnType().getConstructor(List.class).newInstance(imageWebView == null ? List.of() : List.of(webView));
                }
                case "getInstallerPackageName":
                    if (installedApplication.packageName.equals(args[0]) || (imageWebView != null && imageWebView.name.equals(args[0])))
                        return null; // Neither an image module nor a directly launched APK has an installer.
                    throw new IllegalArgumentException("Unknown package " + args[0]);
                case "getComponentEnabledSetting": {
                    android.content.ComponentName component = (android.content.ComponentName) args[0];
                    if ((int) args[1] != 0) throw new SecurityException("Unknown Android user");
                    if (imageWebView != null && imageWebView.name.equals(component.getPackageName()))
                        return PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
                    return installedManifest.components.get(component);
                }
                case "resolveIntent":
                case "queryIntentActivities": {
                    List<ResolveInfo> matches = (int) args[3] == 0 && installedManifest != null
                        ? installedManifest.queryActivities(ArtServices.resolvedIntent((Intent) args[0], (String) args[1]),
                            (long) args[2])
                        : List.of();
                    if (call.getName().equals("resolveIntent")) return matches.isEmpty() ? null : matches.get(0);
                    return call.getReturnType().getConstructor(List.class).newInstance(matches);
                }
                case "getPackageInfo":
                case "getApplicationInfo": {
                    PackageInfo info = getPackageInfo((String) args[0], (long) args[1], (int) args[2]);
                    return call.getName().equals("getPackageInfo") || info == null ? info : info.applicationInfo;
                }
                case "getPackageUid": {
                    PackageInfo info = getPackageInfo((String) args[0], (long) args[1], (int) args[2]);
                    return info == null ? -1 : info.applicationInfo.uid;
                }
                case "getPackagesForUid": {
                    String name = packageNameForUid((int) args[0]);
                    return name == null ? null : new String[]{name};
                }
                case "getNameForUid": return packageNameForUid((int) args[0]);
                case "getServiceInfo":
                    return getComponentInfo(args, PackageManager.GET_SERVICES, info -> info.services);
                case "getActivityInfo":
                    return getComponentInfo(args, PackageManager.GET_ACTIVITIES, info -> info.activities);
                case "getReceiverInfo":
                    return getComponentInfo(args, PackageManager.GET_RECEIVERS, info -> info.receivers);
                case "getProviderInfo":
                    return getComponentInfo(args, PackageManager.GET_PROVIDERS, info -> info.providers);
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
        services.put("activity", service("android.app.IActivityManager", (instance, call, args) -> {
            switch (call.getName()) {
                case "getContentProvider": return null;
                case "addPackageDependency":
                    if (imageWebView != null && imageWebView.name.equals(args[0])) return null; // The image stays mounted for this process.
                    throw new IllegalArgumentException("Unknown package dependency " + args[0]);
                case "handleApplicationWtf": return false;
                case "getMemoryInfo": {
                    android.app.ActivityManager.MemoryInfo memory = (android.app.ActivityManager.MemoryInfo) args[0];
                    long[] values = new long[2];
                    method(android.os.Process.class, "readProcLines", String.class, String[].class, long[].class)
                        .invoke(null, "/proc/meminfo", new String[]{"MemTotal:", "MemAvailable:"}, values);
                    if (values[0] <= 0) throw new IllegalStateException("Guest memory snapshot unavailable");
                    memory.totalMem = values[0] * 1024;
                    memory.availMem = values[1] * 1024;
                    memory.advertisedMem = memory.totalMem;
                    // This software host has no Android low-memory killer threshold.
                    memory.threshold = 0;
                    memory.lowMemory = false;
                    return null;
                }
                case "checkPermission":
                case "checkPermissionForDevice":
                    return installedApplication != null && (int) args[2] == installedApplication.uid
                        && permissionGranted((String) args[0], args.length < 4 ? Context.DEVICE_ID_DEFAULT : (int) args[3])
                        ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
                case "registerReceiverWithFeature": return ArtServices.broadcasts.register(args);
                case "unregisterReceiver": ArtServices.broadcasts.unregister((IInterface) args[0]); return null;
                case "broadcastIntentWithFeature": return ArtServices.broadcasts.broadcast(args);
                case "bindServiceInstance":
                    if (isolatedServices != null && isolatedServices.targetsImage((Intent) args[2]))
                        return isolatedServices.bind(args);
                    break;
                case "unbindService": {
                    boolean isolated = isolatedServices != null && isolatedServices.unbind((IInterface) args[0]);
                    boolean local = ArtServices.serviceHost != null && (boolean) MacActivityServices.call(instance, call, args);
                    return isolated || local;
                }
            }
            return MacActivityServices.call(instance, call, args);
        }));
        String controllerType = "android.app.IActivityClientController";
        IBinder controller = service(controllerType, ArtServices.activities::call);
        services.put("activity_task", service("android.app.IActivityTaskManager", (instance, call, args) -> {
            if (call.getName().equals("getActivityClientController")) return controller.queryLocalInterface(controllerType);
            if (call.getName().equals("getTasks")) {
                // The only hosted task is a standard task on the primary display, eligible for recents.
                return ArtServices.activities.runningTasks(Binder.getCallingUid(), (int) args[0],
                    (boolean) args[2], (int) args[3]);
            }
            if (call.getName().equals("startActivity")) {
                String owner = (String) args[1];
                Intent intent = (Intent) args[3];
                IBinder caller = (IBinder) args[5];
                String who = (String) args[6];
                int request = (int) args[7];
                if (intent != null && ArtPermissions.ACTION.equals(intent.getAction()))
                    return completePermissionRequest(owner, intent, caller, who, request);
                return ArtServices.activities.start(owner, intent, caller, who, request);
            }
            throw new UnsupportedOperationException(call.toString());
        }));
        services.put("user", service("android.os.IUserManager", (instance, call, args) -> {
            switch (call.getName()) {
                case "isUserUnlocked":
                case "isUserUnlockingOrUnlocked": return (int) args[0] == 0;
                case "getApplicationRestrictions":
                case "getApplicationRestrictionsForUser":
                    if (installedApplication == null || !installedApplication.packageName.equals(args[0])
                            || (args.length > 1 && (int) args[1] != 0))
                        throw new SecurityException("Application restrictions are available only for the current APK and user");
                    return new android.os.Bundle(); // The standalone Android user has no administrator profile.
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
        File storage = new File("/storage/emulated/0");
        if (!storage.isDirectory() && !storage.mkdirs()) throw new IllegalStateException("Cannot create guest storage");
        Class<?> builder = Class.forName("android.os.storage.StorageVolume$Builder");
        Object volumeBuilder = builder.getConstructor(String.class, File.class, String.class,
            android.os.UserHandle.class, String.class).newInstance("emulated;0", storage, "Stone",
                android.os.Process.myUserHandle(), android.os.Environment.MEDIA_MOUNTED);
        builder.getMethod("setPrimary", boolean.class).invoke(volumeBuilder, true);
        builder.getMethod("setEmulated", boolean.class).invoke(volumeBuilder, true);
        android.os.storage.StorageVolume volume = (android.os.storage.StorageVolume) builder.getMethod("build").invoke(volumeBuilder);
        services.put("mount", service("android.os.storage.IStorageManager", (instance, call, args) -> {
            if (installedApplication == null) throw new IllegalStateException("Application is not bound");
            String name = installedApplication.packageName;
            switch (call.getName()) {
                case "getVolumeList":
                    if (!name.equals(args[1]) || ((int) args[0] != 0 && (int) args[0] != installedApplication.uid))
                        throw new SecurityException("Storage query outside current application");
                    return new android.os.storage.StorageVolume[]{volume};
                case "mkdirs": {
                    File requested = new File((String) args[1]).getCanonicalFile();
                    if (!name.equals(args[0]) || !List.of("data", "obb", "media").stream()
                            .anyMatch(kind -> requested.toPath().startsWith(new File(storage, "Android/" + kind + "/" + name).toPath())))
                        throw new SecurityException("Directory outside application storage");
                    if (!requested.isDirectory() && !requested.mkdirs()) throw new IOException("Cannot create " + requested);
                    return null;
                }
                default: throw new UnsupportedOperationException(call.toString());
            }
        }));
        Class<?> manager = Class.forName("android.os.ServiceManager");
        services.put("webviewupdate", service("android.webkit.IWebViewUpdateService", (instance, call, args) -> {
            if (imageWebView == null) throw new IllegalStateException("No WebView provider installed");
            return imageWebView.call(call);
        }));
        manager.getMethod("initServiceCache", Map.class).invoke(null, services);
        String registryType = "android.os.IServiceManager";
        Class<?> metadataType = Class.forName("android.os.ServiceWithMetadata");
        IBinder registry = service(registryType, (instance, call, args) -> {
            switch (call.getName()) {
                case "getService":
                case "checkService": return services.get(args[0]);
                case "getService2":
                case "checkService2": {
                    Object metadata = metadataType.getConstructor().newInstance();
                    set(metadata, "service", services.get(args[0]));
                    return call.getReturnType().getMethod("serviceWithMetadata", metadataType).invoke(null, metadata);
                }
                case "isDeclared": return services.containsKey(args[0]);
                default: throw new UnsupportedOperationException(call.toString());
            }
        });
        field(manager, "sServiceManager").set(null, registry.queryLocalInterface(registryType));
        Class<?> memory = Class.forName("com.android.internal.os.ApplicationSharedMemory");
        Object shared = memory.getMethod("create").invoke(null);
        memory.getMethod("setInstance", memory).invoke(null, shared);
        Class.forName("android.view.ThreadedRenderer").getField("sRendererEnabled").setBoolean(null, false);
        Class.forName("android.graphics.Typeface").getMethod("loadPreinstalledSystemFontMap").invoke(null);
    }

    private static boolean permissionGranted(String name, int device) {
        return device == Context.DEVICE_ID_DEFAULT && grantedPermissions.contains(name);
    }

    private static int completePermissionRequest(String owner, Intent intent, IBinder caller, String who, int request) {
        if (request < 0 || installedManifest == null || !installedApplication.packageName.equals(owner)
                || ArtPermissions.resolve(installedManifest, intent) == null) return -94;
        String[] names = intent.getStringArrayExtra(ArtPermissions.NAMES);
        Intent data = null;
        if (names != null) {
            int[] results = new int[names.length];
            for (int i = 0; i < names.length; i++)
                results[i] = permissionGranted(names[i], Context.DEVICE_ID_DEFAULT)
                    ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
            data = new Intent().putExtra(ArtPermissions.NAMES, names).putExtra(ArtPermissions.RESULTS, results);
        }
        // Wait for Activity.requestPermissions to mark the request in flight before dispatching its result.
        return ArtServices.activities.postLocalResult(caller, who, request, Activity.RESULT_OK, data);
    }

    private static int networkState() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> interfaces = java.net.NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                java.net.NetworkInterface network = interfaces.nextElement();
                if (network.isUp() && !network.isLoopback() && network.getInetAddresses().hasMoreElements()) {
                    return ArtConnectivity.CONNECTED | ArtConnectivity.INTERNET;
                }
            }
        } catch (java.net.SocketException unavailable) {
            return 0;
        }
        return 0;
    }

    private static int jobConditions() {
        int flags = deviceServices.jobConditions();
        if ((networkState() & ArtConnectivity.CONNECTED) != 0) flags |= 4;
        long free = new File(installedApplication.dataDir).getUsableSpace();
        return flags | (free >= 500 * 1024 * 1024L ? 64 : 0);
    }

    private static PackageInfo getPackageInfo(String name, long flags, int user) throws ReflectiveOperationException {
        int bootModes = PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
        if ((flags & bootModes) == 0) flags |= bootModes; // The standalone Android user is unlocked.
        if (user == 0 && imageWebView != null && imageWebView.name.equals(name)) return imageWebView.info((int) flags);
        if (parsedPackage == null || installedApplication == null || !installedApplication.packageName.equals(name)
                || user != 0) return null;
        PackageInfo info = generateInfo(parsedPackage, (int) flags, grantedPermissions);
        if (info != null) {
            info.applicationInfo.dataDir = installedApplication.dataDir;
            info.applicationInfo.nativeLibraryDir = installedApplication.nativeLibraryDir;
        }
        return info;
    }

    private static String packageNameForUid(int uid) {
        if (parsedPackage != null && installedApplication != null && installedApplication.uid == uid)
            return installedApplication.packageName;
        return imageWebView != null && imageWebView.uid == uid ? imageWebView.name : null;
    }

    private static ComponentInfo getComponentInfo(Object[] args, int componentFlag,
            Function<PackageInfo, ComponentInfo[]> components) throws ReflectiveOperationException {
        ComponentName name = (ComponentName) args[0];
        long flags = (long) args[1];
        int user = (int) args[2];
        boolean local = installedApplication != null && installedApplication.packageName.equals(name.getPackageName());
        // The stored per-app overrides can enable a component disabled in the manifest.
        long match = local ? flags | PackageManager.MATCH_DISABLED_COMPONENTS : flags;
        PackageInfo info = getPackageInfo(name.getPackageName(), match | componentFlag, user);
        if (info == null) return null;
        ComponentInfo[] declared = components.apply(info);
        if (declared == null) return null;
        for (ComponentInfo component : declared) {
            if (!name.getClassName().equals(component.name)) continue;
            if (local && (flags & PackageManager.MATCH_DISABLED_COMPONENTS) == 0
                    && !installedManifest.components.enabled(component)) return null;
            return component;
        }
        return null;
    }

    static PackageInfo generateInfo(Object parsed, int flags, Set<String> grants) throws ReflectiveOperationException {
        Class<?> state = Class.forName("android.content.pm.pkg.FrameworkPackageUserState");
        Class<?> parser = Class.forName("android.content.pm.PackageParser");
        return (PackageInfo) method(parser, "generatePackageInfo", parsed.getClass(), int[].class, int.class,
            long.class, long.class, Set.class, state, int.class).invoke(null, parsed, new int[0], flags,
            0L, 0L, grants, state.getField("DEFAULT").get(null), 0);
    }

    private static ArtApplication loadApplication() throws Exception {
        Class<?> parserType = Class.forName("android.content.pm.PackageParser");
        System.err.println("Stone ART reading APK manifest");
        Object parser = parserType.getConstructor().newInstance();
        Object apk = parserType.getMethod("parsePackage", File.class, int.class).invoke(parser, new File(APK), 0);
        ActivityInfo info = launcherActivity((List<?>) field(apk.getClass(), "activities").get(apk));
        ApplicationInfo applicationInfo = info.applicationInfo;
        if (applicationInfo.processName == null) applicationInfo.processName = applicationInfo.packageName;
        if (info.processName == null) info.processName = applicationInfo.processName;
        applicationInfo.uid = android.os.Process.myUid();
        applicationInfo.sourceDir = APK;
        applicationInfo.publicSourceDir = APK;
        applicationInfo.dataDir = "/data/user/0/" + applicationInfo.packageName;
        set(applicationInfo, "credentialProtectedDataDir", applicationInfo.dataDir);

        Constructor<AssetManager> createAssets = AssetManager.class.getDeclaredConstructor();
        createAssets.setAccessible(true);
        ArtPackage manifest = ArtPackage.open(createAssets.newInstance(), APK, applicationInfo.dataDir);
        installedManifest = manifest;
        if (manifest.packageInfo.requestedPermissions != null) {
            for (String requested : manifest.packageInfo.requestedPermissions) {
                if (android.Manifest.permission.INTERNET.equals(requested)
                        || android.Manifest.permission.ACCESS_NETWORK_STATE.equals(requested)
                        || android.Manifest.permission.ACCESS_WIFI_STATE.equals(requested))
                    grantedPermissions.add(requested);
            }
        }
        System.setProperty("stone.application.process", info.processName);
        ArtServices.broadcasts = new ArtBroadcasts(manifest, 0);
        userServices.bind(manifest);
        deviceServices.bind(manifest, ArtServices.broadcasts);
        alarms.bind(applicationInfo.packageName);
        File jobsFile = new File(manifest.applicationInfo.dataDir, ".stone-jobs");
        ArtServices.jobs = new ArtJobs(manifest, new MacJobQueue(ApkWindow::jobConditions, jobsFile)::exchange);
        // Channels belong to the application even when the host cannot deliver system notifications.
        ArtServices.notifications = ArtNotifications.localOnly(manifest, 0);
        // Android's stock LoadedApk also appends the native search path for
        // Java-only APKs. Their private, empty ABI directory is a valid path.
        applicationInfo.nativeLibraryDir = ArtNativeLibraries.prepare(applicationInfo).getPath();
        ImageJavaLibraries.apply(apk, applicationInfo);
        method(parserType, "collectCertificates", apk.getClass(), boolean.class).invoke(null, apk, false);
        parsedPackage = apk;
        installedApplication = applicationInfo;
        applicationServices.bind(applicationInfo);
        Class<?> threadType = Class.forName("android.app.ActivityThread");
        System.err.println("Stone ART starting Android application thread");
        Object thread = threadType.getMethod("systemMain").invoke(null);
        imageWebView = ImageWebView.fromImage(parser, thread, applicationInfo.packageName);
        if (imageWebView != null && "1".equals(System.getenv("STONE_ISOLATED_BROWSER"))) {
            IInterface appThread = (IInterface) threadType.getMethod("getApplicationThread").invoke(thread);
            isolatedServices = new MacIsolatedServices(imageWebView, applicationInfo.packageName, appThread);
            MacIsolatedServiceProcess.startBinderWorkers();
            System.err.println("Stone ART isolated service broker initialized");
        }
        Class<?> loadedType = Class.forName("android.app.LoadedApk");
        Class<?> compatibility = Class.forName("android.content.res.CompatibilityInfo");
        Object loaded = threadType.getMethod("getPackageInfoNoCheck", ApplicationInfo.class, compatibility)
            .invoke(thread, applicationInfo, compatibility.getField("DEFAULT_COMPATIBILITY_INFO").get(null));
        // Application.getProcessName() is available even inside attachBaseContext.
        Class<?> boundType = Class.forName("android.app.ActivityThread$AppBindData");
        Constructor<?> createBound = boundType.getDeclaredConstructor();
        createBound.setAccessible(true);
        Object bound = createBound.newInstance();
        set(bound, "info", loaded);
        set(bound, "appInfo", applicationInfo);
        set(bound, "processName", info.processName);
        set(thread, "mBoundApplication", bound);
        ClassLoader loader = (ClassLoader) loadedType.getMethod("getClassLoader").invoke(loaded);
        MacActivityServices.install(manifest, loader);
        Class<?> contextType = Class.forName("android.app.ContextImpl");
        Context context = (Context) method(contextType, "createAppContext", threadType, loadedType)
            .invoke(null, thread, loaded);
        MacNetworkStats.initialize(context);
        installSettings(thread, context);
        System.err.println("Stone ART bound " + context.getPackageName() + " in process " + Application.getProcessName());

        Instrumentation instrumentation = (Instrumentation) threadType.getMethod("getInstrumentation").invoke(thread);
        Thread.currentThread().setContextClassLoader(loader);
        Application application = instrumentation.newApplication(loader,
            applicationInfo.className == null ? Application.class.getName() : applicationInfo.className, context);
        set(thread, "mInitialApplication", application);
        set(loaded, "mApplication", application);
        method(contextType, "setOuterContext", Context.class).invoke(context, application);
        System.err.println("Stone ART attached Application " + application.getClass().getName());
        ArtApplication running = new ArtApplication(manifest, context, application, thread, loaded,
            () -> System.exit(0), true);
        ArtServices.activities.setApplication(running, false);
        instrumentation.callApplicationOnCreate(application);
        System.err.println("Stone ART completed Application.onCreate");
        return running;
    }

    static void bindIsolatedApplication(ImageWebView image, ApplicationInfo info) {
        imageWebView = image;
        installedApplication = info;
    }

    private static void installSettings(Object thread, Context context) throws ReflectiveOperationException {
        ContentProvider provider = new ArtSettingsProvider();
        ProviderInfo info = new ProviderInfo();
        info.applicationInfo = context.getApplicationInfo();
        info.packageName = context.getPackageName();
        info.name = provider.getClass().getName();
        info.authority = "settings";
        info.enabled = true;
        provider.attachInfo(context, info);
        Class<?> holderType = Class.forName("android.app.ContentProviderHolder");
        Object holder = holderType.getConstructor(ProviderInfo.class).newInstance(info);
        set(holder, "provider", method(ContentProvider.class, "getIContentProvider").invoke(provider));
        set(holder, "noReleaseNeeded", true);
        method(thread.getClass(), "installProvider", Context.class, holderType, ProviderInfo.class,
               boolean.class, boolean.class, boolean.class).invoke(thread, context, holder, info, false, true, true);
    }

    private static ActivityInfo launcherActivity(List<?> activities) throws ReflectiveOperationException {
        for (Object activity : activities) {
            Field intents = field(activity.getClass().getSuperclass(), "intents");
            for (Object item : (List<?>) intents.get(activity)) {
                IntentFilter filter = (IntentFilter) item;
                if (filter.hasAction(Intent.ACTION_MAIN) && filter.hasCategory(Intent.CATEGORY_LAUNCHER)) {
                    return (ActivityInfo) field(activity.getClass(), "info").get(activity);
                }
            }
        }
        throw new IllegalArgumentException("APK has no launcher Activity");
    }

    private void frame() {
        try {
            Activity next = running.currentActivity(null);
            if (next != null) {
                if (activity != next) {
                    activity = next;
                    decor = next.getWindow().getDecorView();
                    root = ArtServices.windows.showActivity(next);
                    ArtServices.windows.focusChanged(decor, true);
                    System.err.println("Stone ART presenting " + next.getClass().getName());
                }
                draw();
            }
        } catch (IOException | ReflectiveOperationException error) {
            throw new IllegalStateException("Could not present Android window", error);
        }
        handler.postDelayed(this::frame, 50);
    }

    private void draw() throws IOException, ReflectiveOperationException {
        boolean layout = decor.isLayoutRequested() || decor.getWidth() != WIDTH || decor.getHeight() != HEIGHT;
        root.prepareFrame(WIDTH, HEIGHT);
        decor.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                      View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, WIDTH, HEIGHT);
        ArtSurfaceViews.suppressCompositor(decor);
        root.updateSurfaces();
        android.view.ViewTreeObserver observer = decor.getViewTreeObserver();
        if (layout) observer.dispatchOnGlobalLayout();
        if (observer.dispatchOnPreDraw()) return;
        bitmap.eraseColor(0xffffffff);
        root.draw(canvas, null, layout);
        ArtServices.windows.draw(canvas, WIDTH, HEIGHT, null);
        if (lastFrame != null && bitmap.sameAs(lastFrame)) return;
        if (lastFrame != null) lastFrame.recycle();
        lastFrame = bitmap.copy(Bitmap.Config.ARGB_8888, false);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, frame)) {
            throw new IOException("Android Bitmap could not encode the frame");
        }
        output.writeInt(frame.size());
        frame.writeTo(output);
        output.flush();
    }

    private void readInput() {
        try (DataInputStream input = new DataInputStream(new FileInputStream(FileDescriptor.in))) {
            while (true) {
                int action;
                try { action = input.readInt(); }
                catch (EOFException closed) { break; }
                int x = input.readInt();
                int y = input.readInt();
                if (action == INSERT_TEXT && x > 0 && x <= MAX_TEXT_BYTES && y == 0) {
                    byte[] bytes = new byte[x];
                    input.readFully(bytes);
                    String text = new String(bytes, StandardCharsets.UTF_8);
                    handler.post(() -> edit(action, text, false));
                    continue;
                }
                if (y == 0 && ((action == DELETE_TEXT && (x == 0 || x == 1))
                        || ((action == SELECT_ALL || action == ENTER) && x == 0))) {
                    handler.post(() -> edit(action, null, x == 1));
                    continue;
                }
                if (action == COPY && x > 0 && y == 0) {
                    handler.post(() -> copyToHost(x));
                    continue;
                }
                if (action == THERMAL_STATUS && x >= 0 && x <= 3 && y == 0) {
                    deviceServices.updateThermalStatus(x);
                    continue;
                }
                if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_MOVE) {
                    throw new IOException("Invalid window input operation " + action);
                }
                handler.post(() -> dispatch(action, x, y));
            }
            handler.post(() -> System.exit(0));
        } catch (IOException error) {
            error.printStackTrace();
            System.exit(1);
        }
    }

    private View focusedEditor() {
        View popup = ArtServices.windows.keyTarget();
        View editor = popup != null ? popup.findFocus() : activity == null ? null : activity.getCurrentFocus();
        return editor != null && editor.isAttachedToWindow() ? editor : null;
    }

    private void copyToHost(int request) {
        View editor = focusedEditor();
        String text = null;
        if (editor != null) {
            ArtClipboard clipboard = userServices.localClipboard();
            long before = clipboard.revision();
            try (ArtInputMethod.TextSession input = new ArtInputMethod.TextSession()) {
                if (input.edit(editor, connection -> connection.performContextMenuAction(android.R.id.copy)))
                    text = clipboard.localTextSince(before);
            } catch (IllegalArgumentException | UnsupportedOperationException rejected) {
                android.util.Log.w("StoneClipboard", "Android editor rejected the clipboard copy", rejected);
            }
        }
        byte[] bytes = text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_TEXT_BYTES) bytes = new byte[0];
        try {
            // The negative frame header distinguishes this bounded reply from a PNG.
            output.writeInt(-1);
            output.writeInt(request);
            output.writeInt(bytes.length);
            output.write(bytes);
            output.flush();
        } catch (IOException error) {
            throw new IllegalStateException("Could not send the copied text to the Mac window", error);
        }
    }

    private void edit(int action, String text, boolean forward) {
        View editor = focusedEditor();
        if (editor == null) return;
        try (ArtInputMethod.TextSession input = new ArtInputMethod.TextSession()) {
            switch (action) {
                case INSERT_TEXT: input.commitText(editor, text); break;
                case SELECT_ALL: input.edit(editor, connection -> connection.performContextMenuAction(android.R.id.selectAll)); break;
                case ENTER: input.enter(editor); break;
                case DELETE_TEXT:
                    input.edit(editor, connection -> {
                        CharSequence selected = connection.getSelectedText(0);
                        if (selected != null && selected.length() != 0) return connection.commitText("", 1);
                        return connection.deleteSurroundingTextInCodePoints(forward ? 0 : 1, forward ? 1 : 0);
                    });
                    break;
                default: throw new AssertionError("Unexpected window edit " + action);
            }
        }
    }

    private void dispatch(int action, int x, int y) {
        long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) downTime = now;
        MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
        pointer.id = 0;
        pointer.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords position = new MotionEvent.PointerCoords();
        position.x = x;
        position.y = y;
        position.pressure = action == MotionEvent.ACTION_UP ? 0 : 1;
        position.size = 1;
        MotionEvent event = MotionEvent.obtain(downTime, now, action, 1,
            new MotionEvent.PointerProperties[]{pointer}, new MotionEvent.PointerCoords[]{position},
            0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            if (!ArtServices.windows.dispatchTouch(event)) activity.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }

    }

    private static IBinder service(String descriptor, InvocationHandler handler) throws ClassNotFoundException {
        Binder binder = new Binder();
        Class<?> type = Class.forName(descriptor);
        IInterface local = (IInterface) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (instance, call, args) -> {
                if (call.getName().equals("asBinder")) return binder;
                return handler.invoke(instance, call, args);
            });
        binder.attachInterface(local, descriptor);
        return binder;
    }

    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        field(target.getClass(), name).set(target, value);
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Method method(Class<?> type, String name, Class<?>... parameters) throws ReflectiveOperationException {
        Method method = type.getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method;
    }
}
