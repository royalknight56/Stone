package com.trebledot.stone.runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Parcel;
import android.util.AtomicFile;
import android.util.Base64;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/** Application-owned notification channels and Android toast windows. */
final class ArtNotifications {
    private final ArtPackage apk;
    private final int user;
    final ArtToasts toasts = new ArtToasts();
    private final Map<String, NotificationChannel> channels = new HashMap<>();
    private final java.util.Set<String> deleted = new java.util.HashSet<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(action -> {
        Thread thread = new Thread(action, "Stone notifications"); thread.setDaemon(true); return thread;
    });
    private boolean warned;

    ArtNotifications(ArtPackage apk, int user) {
        this.apk = apk;
        this.user = user;
        try { loadChannels(); }
        catch (Exception error) { Log.w("StoneNotifications", "Cannot read notification channels", error); }
    }

    private NotificationChannel channel(Notification notification) {
        if (notification == null) throw new IllegalArgumentException("Missing notification");
        NotificationChannel channel = channels.get(notification.getChannelId());
        if (channel == null || deleted.contains(channel.getId())) throw new IllegalArgumentException("Notification channel does not exist");
        return channel;
    }
    void validateForeground(Notification notification) {
        channel(notification);
        if (notification.getSmallIcon() == null) throw new IllegalArgumentException("Foreground notification requires a small icon");
    }

    private void owner(Object name) { if (!apk.applicationInfo.packageName.equals(name)) throw new SecurityException("Notification package is outside the current application"); }
    private void user(Object value) { if (!(value instanceof Integer) || (Integer) value != user) throw new SecurityException("Notification user is outside the current application"); }
    private static NotificationChannel copy(NotificationChannel value) {
        Parcel parcel = Parcel.obtain();
        try { value.writeToParcel(parcel, 0); parcel.setDataPosition(0); return NotificationChannel.CREATOR.createFromParcel(parcel); }
        finally { parcel.recycle(); }
    }
    synchronized Object call(Object instance, Method method, Object[] args) throws Exception {
        owner(args[0]);
        switch (method.getName()) {
            case "enqueueTextToast": return toasts.enqueue(instance,args,true);
            case "enqueueToast": return toasts.enqueue(instance,args,false);
            case "cancelToast": toasts.cancel((android.os.IBinder) args[1]); return null;
            case "finishToken": return null; // Removal is complete before ToastPresenter acknowledges its token.
            case "areNotificationsEnabled": return false;
            case "areNotificationsEnabledForPackage":
                if ((Integer) args[1] != apk.applicationInfo.uid) throw new SecurityException("Notification UID mismatch");
                return false;
            case "getPackageImportance": return NotificationManager.IMPORTANCE_NONE;
            case "createNotificationChannels": {
                List<?> values = (List<?>) args[1].getClass().getMethod("getList").invoke(args[1]);
                for (Object value : values) {
                    NotificationChannel next = copy((NotificationChannel) value);
                    if (next.getId() == null || next.getId().isEmpty() || next.getId().length() > 1024) throw new IllegalArgumentException("Invalid notification channel ID");
                    NotificationChannel previous = channels.get(next.getId());
                    if (previous != null) {
                        NotificationChannel merged = copy(previous); merged.setName(next.getName()); merged.setDescription(next.getDescription());
                        merged.setImportance(Math.min(previous.getImportance(), next.getImportance())); next = merged;
                    }
                    if (!channels.containsKey(next.getId()) && channels.size() >= 512) throw new IllegalStateException("Too many notification channels");
                    next.setBypassDnd(false); channels.put(next.getId(), next); deleted.remove(next.getId());
                }
                worker.execute(this::saveChannels); return null;
            }
            case "getNotificationChannels":
                owner(args[1]); user(args[2]);
                List<NotificationChannel> values = new ArrayList<>();
                for (NotificationChannel channel : channels.values()) if (!deleted.contains(channel.getId())) values.add(copy(channel));
                return method.getReturnType().getConstructor(List.class).newInstance(values);
            case "getNotificationChannel":
            case "getConversationNotificationChannel": {
                user(args[1]); owner(args[2]);
                NotificationChannel channel = channels.get((String) args[3]);
                if (method.getName().equals("getConversationNotificationChannel") && args[5] != null) {
                    for (NotificationChannel candidate : channels.values()) if (!deleted.contains(candidate.getId())
                            && args[3].equals(candidate.getParentChannelId()) && args[5].equals(candidate.getConversationId())) return copy(candidate);
                    if (!(Boolean) args[4]) return null;
                }
                return channel == null || deleted.contains(channel.getId()) ? null : copy(channel);
            }
            case "deleteNotificationChannel": {
                String channel = (String) args[1];
                if (channels.containsKey(channel)) deleted.add(channel);
                worker.execute(this::saveChannels); return null;
            }
            case "enqueueNotificationWithTag": {
                owner(args[1]); user(args[5]);
                channel((Notification) args[4]);
                return null;
            }
            case "cancelNotificationWithTag":
                owner(args[1]); user(args[4]); return null;
            case "cancelAllNotifications":
                user(args[1]); return null;
            case "getAppActiveNotifications":
                user(args[1]);
                return method.getReturnType().getConstructor(List.class).newInstance(List.of());
            case "isNotificationPolicyAccessGranted": return false;
            case "isPackagePaused": return false;
            case "canNotifyAsPackage": return apk.applicationInfo.packageName.equals(args[1]);
            default: throw new UnsupportedOperationException("ART notification service: " + method);
        }
    }
    private File channelFile() { return new File(apk.applicationInfo.dataDir, ".stone-notification-channels.properties"); }
    private synchronized void loadChannels() throws IOException {
        File file = channelFile(); if (!file.isFile()) return;
        if (file.length() > 2 * 1024 * 1024) throw new IOException("Notification channels are too large");
        Properties state = new Properties(); try (FileInputStream input = new FileInputStream(file)) { state.load(input); }
        if (!"1".equals(state.getProperty("format"))) throw new IOException("Invalid notification channels");
        for (String key : state.stringPropertyNames()) if (key.startsWith("channel.")) {
            byte[] bytes = Base64.decode(state.getProperty(key), Base64.DEFAULT);
            Parcel parcel = Parcel.obtain();
            try { parcel.unmarshall(bytes, 0, bytes.length); parcel.setDataPosition(0); NotificationChannel channel = NotificationChannel.CREATOR.createFromParcel(parcel);
                channels.put(channel.getId(), channel); if ("true".equals(state.getProperty("deleted." + key.substring(8)))) deleted.add(channel.getId()); }
            finally { parcel.recycle(); }
        }
    }
    private void saveChannels() {
        try {
            Properties state = new Properties(); state.setProperty("format", "1");
            synchronized (this) { for (NotificationChannel channel : channels.values()) {
                String key = Base64.encodeToString(channel.getId().getBytes(java.nio.charset.StandardCharsets.UTF_8), Base64.NO_WRAP);
                Parcel parcel = Parcel.obtain();
                try { channel.writeToParcel(parcel, 0); state.setProperty("channel." + key, Base64.encodeToString(parcel.marshall(), Base64.NO_WRAP)); }
                finally { parcel.recycle(); }
                if (deleted.contains(channel.getId())) state.setProperty("deleted." + key, "true");
            } }
            AtomicFile file = new AtomicFile(channelFile()); FileOutputStream output = file.startWrite();
            try { state.store(output, "Stone notification channels"); file.finishWrite(output); }
            catch (Exception error) { file.failWrite(output); throw error; }
        } catch (Exception error) {
            if (!warned) Log.w("StoneNotifications", "Could not save notification channels", error);
            warned = true;
        }
    }
}
