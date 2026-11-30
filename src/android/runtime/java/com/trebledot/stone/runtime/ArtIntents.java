package com.trebledot.stone.runtime;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** PendingIntent identity and delivery for application-local Android components. */
final class ArtIntents {
    private final ArtPackage apk;
    private final int user;
    private final ArtBroadcasts broadcasts;
    private final ArtServiceHost services;
    private final Map<Key, Record> records = new HashMap<>();
    private final Map<IBinder, Record> tokens = new HashMap<>();
    private static final int BROADCAST = 1, ACTIVITY = 2, SERVICE = 4, FOREGROUND_SERVICE = 5;

    private static final class Key {
        final int type, code, flags;
        final Intent.FilterComparison intent;
        final String resolvedType;
        Key(int type, int code, int flags, Intent intent, String resolvedType) {
            this.type = type; this.code = code; this.flags = flags;
            this.intent = new Intent.FilterComparison(intent.cloneFilter()); this.resolvedType = resolvedType;
        }
        @Override public int hashCode() { return Objects.hash(type, code, flags, intent, resolvedType); }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Key)) return false;
            Key key = (Key) other;
            return type == key.type && code == key.code && flags == key.flags && intent.equals(key.intent) && Objects.equals(resolvedType, key.resolvedType);
        }
    }
    private static final class Record {
        final Key key;
        Intent intent;
        IInterface sender;
        boolean cancelled;
        Record(Key key, Intent intent) { this.key = key; this.intent = new Intent(intent); }
    }

    static ArtIntents localOnly(ArtPackage apk, int user, ArtBroadcasts broadcasts, ClassLoader loader,
            ArtServiceHost services) {
        return new ArtIntents(apk, user, broadcasts, services);
    }

    private ArtIntents(ArtPackage apk, int user, ArtBroadcasts broadcasts, ArtServiceHost services) {
        this.apk = apk;
        this.user = user;
        this.broadcasts = broadcasts;
        this.services = services;
    }

    private void validate(Intent intent) {
        String owner = apk.applicationInfo.packageName; ComponentName component = intent.getComponent();
        if (component != null && !owner.equals(component.getPackageName()) || component == null && !owner.equals(intent.getPackage()))
            throw new SecurityException("PendingIntent must target the local application");
    }
    private static boolean serviceSender(int type) { return type == SERVICE || type == FOREGROUND_SERVICE; }

    private void validateServiceTarget(Intent intent) {
        validate(intent);
        ComponentName component = intent.getComponent();
        if (component == null || intent.getPackage() != null && !component.getPackageName().equals(intent.getPackage()))
            throw new IllegalArgumentException("Service PendingIntent requires an explicit local component");
    }
    private void bind(Record record) throws ReflectiveOperationException {
        String descriptor = "android.content.IIntentSender";
        record.sender = ArtServices.service(descriptor, (instance, method, arguments) -> {
            if (!method.getName().equals("send")) throw new UnsupportedOperationException("ART IntentSender: " + method.getName());
            send(record, (Integer) arguments[0], (Intent) arguments[1], (String) arguments[2], (IInterface) arguments[4], (String) arguments[5]);
            return null;
        }).queryLocalInterface(descriptor);
        tokens.put(record.sender.asBinder(), record);
    }

    synchronized IInterface create(Object[] args) throws ReflectiveOperationException {
        int type = (Integer) args[0], flags = (Integer) args[8];
        boolean lookupOnly = (flags & PendingIntent.FLAG_NO_CREATE) != 0;
        Intent[] intents = (Intent[]) args[6];
        boolean service = services != null && serviceSender(type);
        if (type != ACTIVITY && type != BROADCAST && !service || intents == null || intents.length != 1) {
            if (lookupOnly) return null;
            throw new UnsupportedOperationException("ART PendingIntent requires one supported local target");
        }
        String owner = apk.applicationInfo.packageName;
        Intent intent = intents[0];
        if (!owner.equals(args[1]) || (Integer) args[10] != user)
            throw new SecurityException("PendingIntent must target the local application and user");
        if (service) validateServiceTarget(intent);
        else validate(intent);
        int identityFlags = flags & ~(PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_UPDATE_CURRENT);
        String[] types = (String[]) args[7];
        Key key = new Key(type, (Integer) args[5], identityFlags, intent, types == null ? null : types[0]);
        Record existing = records.get(key);
        if ((flags & PendingIntent.FLAG_CANCEL_CURRENT) != 0 && existing != null) { cancelLocal(existing); existing = null; }
        if (existing != null) {
            if ((flags & PendingIntent.FLAG_UPDATE_CURRENT) != 0) {
                Intent updated = new Intent(existing.intent);
                updated.replaceExtras(intent);
                existing.intent = updated;
            }
            return existing.sender;
        }
        if (lookupOnly) return null;
        Record record = new Record(key, intent);
        bind(record);
        records.put(key, record);
        return record.sender;
    }

    synchronized void cancel(IInterface sender) { Record record = tokens.get(sender.asBinder()); if (record != null) cancelLocal(record); }
    private void cancelLocal(Record record) { record.cancelled = true; records.remove(record.key, record); }

    synchronized Object info(IInterface sender) throws ReflectiveOperationException {
        Record record = tokens.get(sender.asBinder());
        return Class.forName("android.app.ActivityManager$PendingIntentInfo")
            .getConstructor(String.class, int.class, boolean.class, int.class)
            .newInstance(record == null ? null : apk.applicationInfo.packageName, record == null ? -1 : apk.applicationInfo.uid,
                record != null && (record.key.flags & PendingIntent.FLAG_IMMUTABLE) != 0, record == null ? 0 : record.key.type);
    }

    int send(Object[] args) throws ReflectiveOperationException {
        IInterface target = (IInterface) args[1];
        Record record;
        synchronized (this) { record = tokens.get(target.asBinder()); }
        if (record != null) return send(record, (Integer) args[3], (Intent) args[4], (String) args[5], (IInterface) args[6], (String) args[7]);
        Class.forName("android.content.IIntentSender").getMethod("send", int.class, Intent.class, String.class, IBinder.class,
            Class.forName("android.content.IIntentReceiver"), String.class, Bundle.class)
            .invoke(target, args[3], args[4], args[5], args[2], args[6], args[7], args[8]);
        return 0;
    }

    private int send(Record record, int code, Intent extra, String resolvedType, IInterface finished, String requiredPermission)
            throws ReflectiveOperationException {
        Intent intent;
        synchronized (this) {
            if (record.cancelled) return -96;
            if (requiredPermission != null) throw new UnsupportedOperationException("Permission-filtered PendingIntent delivery is not connected yet");
            intent = new Intent(record.intent);
            if (extra != null && (record.key.flags & PendingIntent.FLAG_IMMUTABLE) == 0) intent.fillIn(extra, record.key.flags);
            if (serviceSender(record.key.type)) validateServiceTarget(intent);
            if ((record.key.flags & PendingIntent.FLAG_ONE_SHOT) != 0) cancelLocal(record);
        }
        String type = record.key.resolvedType == null ? resolvedType : record.key.resolvedType;
        int result = 0;
        if (record.key.type == ACTIVITY) result = ArtServices.activities.start(apk.applicationInfo.packageName, intent, null, null, -1);
        else if (record.key.type == BROADCAST) broadcasts.dispatch(intent, type, apk.applicationInfo.uid, apk.applicationInfo.packageName);
        // Foreground state begins when the app Service promotes itself, as with a direct start.
        else if (services.start(intent) == null) result = -96;
        if (result >= 0 && finished != null) Class.forName("android.content.IIntentReceiver")
            .getMethod("performReceive", Intent.class, int.class, String.class, Bundle.class, boolean.class, boolean.class, int.class)
            .invoke(finished, intent, code, null, null, false, false, user);
        return result;
    }
}
