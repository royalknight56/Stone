package com.trebledot.stone.runtime;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Browser-side Android bindings backed by separately launched isolated ART processes. */
final class MacIsolatedServices {
    static final int BROWSER_UID = 10000;
    private static final String REGISTRY = "com.trebledot.stone.IIsolatedServiceRegistry";
    private static final int LOOKUP = IBinder.FIRST_CALL_TRANSACTION + 0x5350;
    private static final int PUBLISH = IBinder.FIRST_CALL_TRANSACTION + 0x5351;
    private static final int RELEASE = IBinder.FIRST_CALL_TRANSACTION + 0x5352;
    private static final int MAX_CHILDREN = 16;
    private final ImageWebView image;
    private final String owner;
    private final IBinder appThread;
    private final Method connected;
    private final Map<ComponentName, Child> children = new HashMap<>();
    private final ExecutorService worker = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "Stone isolated service");
        thread.setDaemon(true);
        return thread;
    });

    private static final class Child {
        final ComponentName key;
        final ComponentName name;
        final Intent intent;
        final String token = UUID.randomUUID().toString().replace("-", "");
        final Map<IBinder, IInterface> connections = new HashMap<>();
        IBinder control;
        IBinder service;
        boolean ready;

        Child(ComponentName key, ComponentName name, Intent intent) {
            this.key = key;
            this.name = name;
            this.intent = intent;
        }
    }

    MacIsolatedServices(ImageWebView image, String owner, IInterface applicationThread) throws ReflectiveOperationException {
        this.image = image;
        this.owner = owner;
        this.appThread = applicationThread.asBinder();
        connected = Class.forName("android.app.IServiceConnection")
            .getMethod("connected", ComponentName.class, IBinder.class, boolean.class);
    }

    boolean targetsImage(Intent intent) {
        return intent != null && intent.getComponent() != null && image.name.equals(intent.getComponent().getPackageName());
    }

    synchronized int bind(Object[] args) throws ReflectiveOperationException {
        if (!(args[0] instanceof IInterface) || ((IInterface) args[0]).asBinder() != appThread
                || !owner.equals(args[7]) || (int) args[8] != 0)
            throw new SecurityException("Isolated service binding is restricted to the current APK");
        Intent intent = (Intent) args[2];
        ComponentName requested = intent.getComponent();
        long flags = ((Number) args[5]).longValue();
        if ((flags & (Integer.toUnsignedLong(Context.BIND_EXTERNAL_SERVICE) | Context.BIND_EXTERNAL_SERVICE_LONG)) == 0)
            return 0;
        if (intent.getPackage() != null && !requested.getPackageName().equals(intent.getPackage())) return 0;
        ServiceInfo selected = image.isolatedService(requested.getClassName());
        if (selected == null) return 0;
        String instance = (String) args[6];
        if (instance != null && !instance.matches("[A-Za-z0-9_.-]{1,128}"))
            throw new IllegalArgumentException("Invalid isolated service instance name");
        String className = instance == null ? selected.name : selected.name + ":" + instance;
        ComponentName key = new ComponentName(image.name, className);
        Child child = children.get(key);
        IInterface connection = (IInterface) args[4];
        if (child == null) {
            if ((flags & Context.BIND_AUTO_CREATE) == 0 || children.size() >= MAX_CHILDREN) return 0;
            ComponentName localName = new ComponentName(owner, selected.name);
            // Android attributes an external service instance to the binding package.
            Intent binding = new Intent(intent).setComponent(localName);
            child = new Child(key, localName, binding);
            child.connections.put(connection.asBinder(), connection);
            children.put(key, child);
            Child start = child;
            worker.execute(() -> start(start, selected.name));
        } else if (child.connections.putIfAbsent(connection.asBinder(), connection) == null && child.ready) {
            Child existing = child;
            worker.execute(() -> notifyConnection(existing, connection, false));
        }
        return 1;
    }

    synchronized boolean unbind(IInterface connection) {
        boolean removed = false;
        for (Child child : new ArrayList<>(children.values())) {
            if (child.connections.remove(connection.asBinder()) == null) continue;
            removed = true;
            if (!child.connections.isEmpty()) continue;
            children.remove(child.key);
            worker.execute(() -> stop(child));
        }
        return removed;
    }

    private synchronized boolean live(Child child) { return children.get(child.key) == child; }

    private void start(Child child, String serviceClass) {
        try {
            registry(LOOKUP, child.token, null); // Reserve before allowing a child to publish.
            if (!live(child)) return;
            if (!control("start " + child.token + " " + owner + " " + serviceClass))
                throw new IOException("Isolated launch was declined by the host");
            long deadline = SystemClock.uptimeMillis() + 15_000;
            IBinder endpoint = null;
            while (live(child) && SystemClock.uptimeMillis() < deadline) {
                endpoint = (IBinder) registry(LOOKUP, child.token, null);
                if (endpoint != null) break;
                SystemClock.sleep(25);
            }
            if (!live(child)) return;
            if (endpoint == null) throw new IOException("Isolated application did not publish a service");
            synchronized (this) {
                if (!live(child)) return;
                child.control = endpoint;
            }
            endpoint.linkToDeath(() -> failed(child), 0);
            IBinder service = MacIsolatedServiceProcess.bind(endpoint, child.intent);
            ArrayList<IInterface> callbacks;
            synchronized (this) {
                if (!live(child)) return;
                child.ready = true;
                child.service = service;
                callbacks = new ArrayList<>(child.connections.values());
            }
            for (IInterface connection : callbacks) notifyConnection(child, connection, false);
        } catch (IOException | ReflectiveOperationException | RemoteException | RuntimeException failure) {
            Log.w("StoneIsolated", "Unable to bind isolated Android service", failure);
            failed(child);
        } finally {
            if (!live(child)) stop(child);
        }
    }

    private void failed(Child child) {
        ArrayList<IInterface> callbacks;
        synchronized (this) {
            if (!children.remove(child.key, child)) return;
            callbacks = new ArrayList<>(child.connections.values());
        }
        for (IInterface connection : callbacks) notifyConnection(child, connection, true);
        worker.execute(() -> stop(child));
    }

    private void notifyConnection(Child child, IInterface connection, boolean dead) {
        synchronized (this) {
            if (!dead && (!live(child) || !child.connections.containsKey(connection.asBinder()))) return;
        }
        try { connected.invoke(connection, child.name, dead ? null : child.service, dead); }
        catch (ReflectiveOperationException failure) { Log.w("StoneIsolated", "Cannot report Android service connection", failure); }
    }

    private void stop(Child child) {
        try {
            IBinder endpoint;
            synchronized (this) { endpoint = child.control; child.control = null; }
            if (endpoint != null) MacIsolatedServiceProcess.unbind(endpoint);
        } catch (RemoteException | RuntimeException failure) { Log.d("StoneIsolated", "Isolated service already disconnected"); }
        try { control("stop " + child.token); }
        catch (IOException failure) { Log.d("StoneIsolated", "Isolated host control was closed"); }
        try { registry(RELEASE, child.token, null); }
        catch (RemoteException | ReflectiveOperationException | RuntimeException failure) { Log.d("StoneIsolated", "Isolated registry was closed"); }
    }

    private static boolean control(String request) throws IOException {
        byte[] line = (request + "\n").getBytes(StandardCharsets.US_ASCII);
        if (line.length > 512) throw new IOException("Isolated service request exceeds the host protocol limit");
        try (LocalSocket control = new LocalSocket()) {
            control.connect(new LocalSocketAddress("/dev/socket/stone_isolated", LocalSocketAddress.Namespace.FILESYSTEM));
            control.setSoTimeout(3_000);
            control.getOutputStream().write(line);
            return control.getInputStream().read() == '1';
        }
    }

    static void publish(String token, IBinder endpoint) throws RemoteException, ReflectiveOperationException {
        if (!Boolean.TRUE.equals(registry(PUBLISH, token, endpoint)))
            throw new SecurityException("Isolated service was not requested by the browser");
    }

    private static Object registry(int operation, String token, IBinder endpoint) throws RemoteException, ReflectiveOperationException {
        IBinder broker = (IBinder) Class.forName("com.android.internal.os.BinderInternal").getMethod("getContextObject").invoke(null);
        if (broker == null) throw new RemoteException("Isolated service registry is unavailable");
        Parcel data = Parcel.obtain(broker);
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(REGISTRY);
            data.writeString(token);
            if (operation == PUBLISH) data.writeStrongBinder(endpoint);
            if (!broker.transact(operation, data, reply, 0)) throw new RemoteException("Isolated registry command is unavailable");
            reply.readException();
            return operation == LOOKUP ? reply.readStrongBinder() : reply.readBoolean();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
