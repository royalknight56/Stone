package com.trebledot.stone.runtime;

import android.app.Application;
import android.app.Instrumentation;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Runs the selected image component and returns its real Service binder from an isolated process. */
final class MacIsolatedServiceProcess extends Binder {
    private static final String DESCRIPTOR = "com.trebledot.stone.IIsolatedServiceProcess";
    private static final int BIND = IBinder.FIRST_CALL_TRANSACTION;
    private static final int UNBIND = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static volatile MacIsolatedServiceProcess running;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Service service;
    private final ComponentName component;
    private final IBinder serviceToken = new Binder();
    private Intent binding;
    private IBinder binder;
    private boolean destroyed;

    private MacIsolatedServiceProcess(Service service, ComponentName component) {
        this.service = service;
        this.component = component;
    }

    static boolean requested() { return System.getenv("STONE_ISOLATED_TOKEN") != null; }

    static void runChild() throws Exception {
        String token = System.getenv("STONE_ISOLATED_TOKEN");
        String owner = System.getenv("STONE_ISOLATED_OWNER");
        String serviceName = System.getenv("STONE_ISOLATED_SERVICE");
        int uid = android.os.Process.myUid();
        if (token == null || !token.matches("[0-9a-f]{32}") || !qualified(owner) || !qualified(serviceName)
                || uid < 99000 || uid > 99999 || !Integer.toString(uid).equals(System.getenv("STONE_ISOLATED_UID")))
            throw new SecurityException("Isolated Android service bootstrap was not authorized");

        Class<?> parserType = Class.forName("android.content.pm.PackageParser");
        Class<?> threadType = Class.forName("android.app.ActivityThread");
        Object thread = threadType.getMethod("systemMain").invoke(null);
        ImageWebView image = ImageWebView.fromImage(parserType.getConstructor().newInstance(), thread, owner);
        ServiceInfo declared = image == null ? null : image.isolatedService(serviceName);
        if (declared == null) throw new SecurityException("Service is not an isolated external image component");

        ApplicationInfo info = new ApplicationInfo(declared.applicationInfo);
        // External services use the caller package for their context, while the actual OS UID is isolated.
        info.packageName = owner;
        info.uid = MacIsolatedServices.BROWSER_UID;
        info.dataDir = "/data/user/0/" + owner;
        set(ApplicationInfo.class, info, "credentialProtectedDataDir", info.dataDir);
        set(ApplicationInfo.class, info, "deviceProtectedDataDir", info.dataDir);
        Class<?> loadedType = Class.forName("android.app.LoadedApk");
        Class<?> compatibility = Class.forName("android.content.res.CompatibilityInfo");
        Object loaded = threadType.getMethod("getPackageInfoNoCheck", ApplicationInfo.class, compatibility)
            .invoke(thread, info, compatibility.getField("DEFAULT_COMPATIBILITY_INFO").get(null));
        ClassLoader loader = image.loader();
        set(loadedType, loaded, "mClassLoader", loader);
        set(loadedType, loaded, "mDefaultClassLoader", loader);

        Class<?> boundType = Class.forName("android.app.ActivityThread$AppBindData");
        Constructor<?> constructor = boundType.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object bound = constructor.newInstance();
        set(boundType, bound, "info", loaded);
        set(boundType, bound, "appInfo", info);
        set(boundType, bound, "processName", declared.processName);
        set(threadType, thread, "mBoundApplication", bound);
        ApkWindow.bindIsolatedApplication(image, info);

        Class<?> contextType = Class.forName("android.app.ContextImpl");
        Method createContext = contextType.getDeclaredMethod("createAppContext", threadType, loadedType);
        createContext.setAccessible(true);
        Context context = (Context) createContext.invoke(null, thread, loaded);
        Instrumentation instrumentation = (Instrumentation) threadType.getMethod("getInstrumentation").invoke(thread);
        Thread.currentThread().setContextClassLoader(loader);
        Application application = instrumentation.newApplication(loader,
            info.className == null ? Application.class.getName() : info.className, context);
        set(threadType, thread, "mInitialApplication", application);
        set(loadedType, loaded, "mApplication", application);
        Method outer = contextType.getDeclaredMethod("setOuterContext", Context.class);
        outer.setAccessible(true);
        outer.invoke(context, application);
        instrumentation.callApplicationOnCreate(application);

        Service service = Class.forName(serviceName, true, loader).asSubclass(Service.class).getConstructor().newInstance();
        MacIsolatedServiceProcess endpoint = new MacIsolatedServiceProcess(service, new ComponentName(owner, serviceName));
        Context serviceContext = (Context) createContext.invoke(null, thread, loaded);
        outer.invoke(serviceContext, service);
        Object activity = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        Method attach = Service.class.getMethod("attach", Context.class, threadType,
            String.class, IBinder.class, Application.class, Object.class);
        attach.invoke(service, serviceContext, thread, serviceName, endpoint.serviceToken, application, activity);
        running = endpoint;
        service.onCreate();
        startBinderWorkers();
        MacIsolatedServices.publish(token, endpoint);
        System.err.println("Stone isolated Android service initialized, uid=" + uid);
        Looper.loop();
    }

    private static boolean qualified(String name) {
        return name != null && name.length() <= 240 && name.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+");
    }

    static boolean stopServiceToken(ComponentName component, IBinder token, int startId) {
        MacIsolatedServiceProcess current = running;
        // Only the bound lifetime exists in this process. stopSelf() leaves the binding alive.
        return current != null && token == current.serviceToken && current.component.equals(component) && startId < 0;
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    static void startBinderWorkers() throws ReflectiveOperationException {
        Method join = Class.forName("com.android.internal.os.BinderInternal").getMethod("joinThreadPool");
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> {
                try { join.invoke(null); }
                catch (ReflectiveOperationException error) { throw new IllegalStateException("Cannot join the ART Binder pool", error); }
            }, "Stone Binder worker");
            thread.setDaemon(true);
            thread.start();
        }
    }

    static IBinder bind(IBinder endpoint, Intent intent) throws RemoteException {
        return transact(endpoint, BIND, intent);
    }

    static void unbind(IBinder endpoint) throws RemoteException { transact(endpoint, UNBIND, null); }

    private static IBinder transact(IBinder endpoint, int command, Intent intent) throws RemoteException {
        Parcel data = Parcel.obtain(endpoint);
        Parcel response = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (command == BIND) data.writeTypedObject(intent, 0);
            if (!endpoint.transact(command, data, response, 0)) throw new RemoteException("Isolated service command rejected");
            response.readException();
            return command == BIND ? response.readStrongBinder() : null;
        } finally {
            response.recycle();
            data.recycle();
        }
    }

    @Override protected boolean onTransact(int command, Parcel data, Parcel response, int flags) throws RemoteException {
        if (command != BIND && command != UNBIND) return super.onTransact(command, data, response, flags);
        if (Binder.getCallingUid() != MacIsolatedServices.BROWSER_UID)
            throw new SecurityException("Only the browser can bind an isolated Android service");
        data.enforceInterface(DESCRIPTOR);
        if (command == BIND) {
            Intent request = data.readTypedObject(Intent.CREATOR);
            data.enforceNoDataAvail();
            if (request == null || !component.equals(request.getComponent())) throw new SecurityException("Isolated service component mismatch");
            request.setExtrasClassLoader(service.getClassLoader());
            IBinder result = onMain(() -> {
                if (destroyed) throw new IllegalStateException("Isolated service is closed");
                if (binding == null) {
                    binder = service.onBind(request);
                    binding = request;
                }
                return binder;
            });
            response.writeNoException();
            response.writeStrongBinder(result);
        } else {
            data.enforceNoDataAvail();
            onMain(() -> {
                if (!destroyed) {
                    destroyed = true;
                    try { if (binding != null) service.onUnbind(binding); }
                    finally { service.onDestroy(); }
                }
                return null;
            });
            response.writeNoException();
        }
        return true;
    }

    private <T> T onMain(Callable<T> action) throws RemoteException {
        FutureTask<T> task = new FutureTask<>(action);
        if (!main.post(task)) throw new RemoteException("Isolated application main Looper is closed");
        try { return task.get(10, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            task.cancel(false);
            throw new RemoteException("Interrupted isolated service lifecycle");
        } catch (TimeoutException timeout) {
            task.cancel(false);
            throw new RemoteException("Timed out waiting for isolated service lifecycle");
        } catch (ExecutionException error) {
            Log.e("StoneIsolated", "Isolated Android service lifecycle failed", error.getCause());
            throw new IllegalStateException("Isolated Android service lifecycle failed", error.getCause());
        }
    }
}
