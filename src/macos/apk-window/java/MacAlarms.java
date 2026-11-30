package com.trebledot.stone.runtime;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/** Delivers application timers inside the running APK session. */
final class MacAlarms {
    private String packageName;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Object, Alarm> pending = new LinkedHashMap<>();
    private final Class<?> completeType = Class.forName("android.app.IAlarmCompleteListener");
    private final IInterface completion = ArtServices.service(completeType.getName(), (instance, call, args) -> {
        if (call.getName().equals("alarmComplete")) return null;
        throw new UnsupportedOperationException(call.toString());
    }).queryLocalInterface(completeType.getName());
    private final Method deliver = Class.forName("android.app.IAlarmListener").getMethod("doAlarm", completeType);

    MacAlarms() throws ReflectiveOperationException {}

    synchronized void bind(String name) {
        packageName = name;
    }

    synchronized Object call(Object instance, Method method, Object[] args) {
        switch (method.getName()) {
            case "set": {
                own(args[0]);
                int type = (int) args[1];
                if (type < AlarmManager.RTC_WAKEUP || type > AlarmManager.ELAPSED_REALTIME)
                    throw new IllegalArgumentException("Invalid alarm type " + type);
                if (args[9] != null || args[10] != null || (long) args[3] == 0 && args[6] != null)
                    throw new SecurityException("Exact PendingIntent alarms, alarm clocks and work attribution are unavailable");
                Object key = key(args[6], args[7]);
                if (key == null || args[6] != null && args[7] != null)
                    throw new IllegalArgumentException("Expected exactly one alarm recipient");
                if (pending.size() >= 128 && !pending.containsKey(key))
                    throw new IllegalStateException("Too many pending alarms");
                remove(key);
                boolean wallClock = type <= AlarmManager.RTC;
                long now = wallClock ? System.currentTimeMillis() : SystemClock.elapsedRealtime();
                long start = (long) args[2];
                // The host cannot wake the Mac for an APK. Wakeup alarms use the session timer.
                long delay = start <= now ? 0 : start - now;
                Alarm alarm = new Alarm(key, (PendingIntent) args[6], (IInterface) args[7], (long) args[4]);
                pending.put(key, alarm);
                alarm.enqueue(delay);
                return null;
            }
            case "remove": remove(key(args[0], args[1])); return null;
            case "removeAll":
                own(args[0]);
                for (Alarm alarm : pending.values()) main.removeCallbacks(alarm);
                pending.clear();
                return null;
            case "canScheduleExactAlarms":
            case "hasScheduleExactAlarm": own(args[0]); return false;
            case "getNextAlarmClock": return null;
            case "getNextWakeFromIdleTime": return 0L;
            case "setTime":
            case "setTimeZone":
            case "getConfigVersion": throw new SecurityException("Access to the host clock is unavailable");
            default: throw new UnsupportedOperationException(method.toString());
        }
    }

    private void own(Object name) {
        if (packageName == null || !packageName.equals(name))
            throw new SecurityException("Alarms are restricted to the current APK");
    }

    private static Object key(Object operation, Object listener) {
        return operation != null ? operation : listener == null ? null : ((IInterface) listener).asBinder();
    }

    private void remove(Object key) {
        Alarm alarm = pending.remove(key);
        if (alarm != null) main.removeCallbacks(alarm);
    }

    private final class Alarm implements Runnable {
        final Object key;
        final PendingIntent operation;
        final IInterface listener;
        final long interval;

        Alarm(Object key, PendingIntent operation, IInterface listener, long interval) {
            this.key = key;
            this.operation = operation;
            this.listener = listener;
            this.interval = Math.max(0, interval);
        }

        void enqueue(long delay) {
            long uptime = SystemClock.uptimeMillis();
            if (!main.postAtTime(this, uptime + Math.min(Long.MAX_VALUE - uptime, delay)))
                pending.remove(key, this);
        }

        @Override public void run() {
            synchronized (MacAlarms.this) {
                if (pending.get(key) != this) return;
                if (interval == 0) pending.remove(key);
                else enqueue(Math.max(60_000, interval));
            }
            try {
                if (operation != null) operation.send();
                else deliver.invoke(listener, completion);
            } catch (PendingIntent.CanceledException | RuntimeException error) {
                synchronized (MacAlarms.this) {
                    if (pending.remove(key, this)) main.removeCallbacks(this);
                }
                if (error instanceof RuntimeException) android.util.Log.w("StoneAlarms", "Android alarm target is unavailable", error);
            } catch (IllegalAccessException | InvocationTargetException error) {
                android.util.Log.w("StoneAlarms", "Cannot deliver an Android alarm", error);
            }
        }
    }
}
