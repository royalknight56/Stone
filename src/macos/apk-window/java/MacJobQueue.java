package com.trebledot.stone.runtime;

import android.app.job.JobInfo;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntSupplier;

/** Job scheduling inside one APK session, with durable jobs owned by its profile. */
final class MacJobQueue {
    private static final int PERSISTED = 32;
    private static final int DEVICE_IDLE = 128;
    private static final int MAX_JOBS = 64;
    private static final int MAX_PAYLOAD = 24576;
    private static final int FIELD_COUNT = 9;
    private static final int FORMAT = 0x534A5131;
    private static final int MAX_STATE_BYTES = 2 * 1024 * 1024;
    private static final long MAX_BACKOFF_MS = 5 * 60 * 60 * 1000L;
    private final IntSupplier conditions;
    private final File state;
    private final Map<String, Entry> jobs = new LinkedHashMap<>();
    private final Map<String, Entry> running = new LinkedHashMap<>();
    private int revision;
    private long nextLease;

    private static final class Entry {
        final String[] fields;
        final String name, id, key, payload;
        final long interval, latency, deadline, initialBackoff;
        final int backoffPolicy, flags;
        long readyAt, deadlineAt;
        String lease;
        int retries;
        boolean stopRequested, cancelled;

        Entry(String[] fields, long now) {
            this.fields = fields;
            name = fields[0];
            id = Integer.toString(Integer.parseInt(fields[1]));
            key = key(name, id);
            payload = fields[2];
            latency = Long.parseLong(fields[3]);
            deadline = Long.parseLong(fields[4]);
            interval = Long.parseLong(fields[5]);
            initialBackoff = Long.parseLong(fields[6]);
            backoffPolicy = Integer.parseInt(fields[7]);
            flags = Integer.parseInt(fields[8]);
            if (name.length() > 128 || name.indexOf('\0') >= 0 || !id.equals(fields[1])
                    || payload.isEmpty() || payload.length() > MAX_PAYLOAD || latency < 0 || deadline < -1
                    || interval < 0 || initialBackoff < 0 || (flags & ~255) != 0
                    || (backoffPolicy != JobInfo.BACKOFF_POLICY_LINEAR && backoffPolicy != JobInfo.BACKOFF_POLICY_EXPONENTIAL))
                throw new IllegalArgumentException("Invalid job record");
            if ((flags & DEVICE_IDLE) != 0)
                throw new UnsupportedOperationException("The macOS window host cannot run idle jobs");
            reset(now);
        }

        boolean persisted() { return (flags & PERSISTED) != 0; }

        void reset(long now) {
            readyAt = after(now, latency);
            deadlineAt = deadline < 0 ? Long.MAX_VALUE : after(now, deadline);
        }
    }

    MacJobQueue(IntSupplier conditions, File state) {
        this.conditions = conditions;
        this.state = state;
        restore();
    }

    private static String key(String namespace, String id) {
        return namespace + '\0' + id;
    }

    synchronized String[] exchange(String[] row) {
        long now = SystemClock.elapsedRealtime();
        switch (row[1]) {
            case "schedule": {
                Entry next = new Entry(Arrays.copyOfRange(row, 2, 2 + FIELD_COUNT), now);
                if (jobs.size() >= MAX_JOBS && !jobs.containsKey(next.key))
                    throw new IllegalStateException("Too many pending jobs");
                Map<String, Entry> updated = new LinkedHashMap<>(jobs);
                Entry previous = updated.put(next.key, next);
                publish(updated);
                cancel(previous);
                break;
            }
            case "get": {
                Entry entry = jobs.get(key(row[2], row[3]));
                return entry == null ? new String[0] : new String[]{entry.payload};
            }
            case "list": {
                if (row.length == 4 && Integer.parseInt(row[3]) != revision) return new String[]{"changed"};
                int offset = Integer.parseInt(row[2]);
                if (offset >= jobs.size()) return new String[]{"end"};
                Entry entry = new ArrayList<>(jobs.values()).get(offset);
                return new String[]{"item", Integer.toString(revision), Integer.toString(offset + 1), entry.name, entry.id, entry.payload};
            }
            case "cancel": {
                Map<String, Entry> updated = new LinkedHashMap<>(jobs);
                Entry previous = updated.remove(key(row[2], row[3]));
                publish(updated);
                cancel(previous);
                break;
            }
            case "cancel-ns":
            case "cancel-all": {
                Map<String, Entry> updated = new LinkedHashMap<>(jobs);
                String namespace = row[1].equals("cancel-ns") ? row[2] : null;
                updated.values().removeIf(entry -> namespace == null || entry.name.equals(namespace));
                ArrayList<Entry> removed = new ArrayList<>(jobs.values());
                removed.removeIf(entry -> updated.containsKey(entry.key));
                publish(updated);
                removed.forEach(MacJobQueue::cancel);
                break;
            }
            case "poll": return poll(now);
            case "accept":
                break; // The lease is already owned by this dispatcher.
            case "stop-accept": {
                Entry entry = running.get(row[2]);
                if (entry != null) entry.stopRequested = false;
                break;
            }
            case "finish": finish(row[2], row[3].equals("1"), now); break;
            case "discard": discard(row[2]); break;
            default: throw new IllegalArgumentException("Unknown job operation " + row[1]);
        }
        return new String[0];
    }

    private String[] poll(long now) {
        for (Entry entry : running.values()) {
            if (entry.stopRequested) return new String[]{"stop", entry.lease, "1"};
        }
        if (jobs.isEmpty()) return new String[0];
        int available = conditions.getAsInt();
        queued: for (Entry entry : jobs.values()) {
            boolean expired = now >= entry.deadlineAt;
            int required = entry.flags & ~PERSISTED;
            if (entry.lease != null || !expired && (now < entry.readyAt || (required & available) != required)) continue;
            for (Entry active : running.values()) {
                if (active.key.equals(entry.key)) continue queued; // Wait for cancellation of its previous run.
            }
            entry.lease = Long.toString(++nextLease);
            running.put(entry.lease, entry);
            return new String[]{"start", entry.lease, entry.name, entry.id, entry.payload, expired ? "1" : "0"};
        }
        return new String[0];
    }

    private static void cancel(Entry entry) {
        if (entry == null) return;
        entry.cancelled = true;
        entry.stopRequested = entry.lease != null;
    }

    private void finish(String lease, boolean retry, long now) {
        Entry entry = running.get(lease);
        if (entry != null && !entry.cancelled) {
            Map<String, Entry> updated = new LinkedHashMap<>(jobs);
            if (retry || entry.interval > 0) {
                Entry next = new Entry(entry.fields, now);
                if (retry) {
                    next.retries = Math.min(entry.retries + 1, 20);
                    long multiplier = entry.backoffPolicy == JobInfo.BACKOFF_POLICY_LINEAR ? next.retries : 1L << (next.retries - 1);
                    long initial = Math.min(MAX_BACKOFF_MS, Math.max(10_000L, entry.initialBackoff));
                    next.readyAt = after(now, Math.min(MAX_BACKOFF_MS, initial * multiplier));
                    next.deadlineAt = Long.MAX_VALUE;
                }
                updated.put(entry.key, next);
            } else updated.remove(entry.key);
            // Keep the lease if the disk update fails so the dispatcher can retry completion.
            publish(updated);
        }
        running.remove(lease);
    }

    private void discard(String lease) {
        Entry entry = running.get(lease);
        if (entry != null && !entry.cancelled) {
            Map<String, Entry> updated = new LinkedHashMap<>(jobs);
            updated.remove(entry.key);
            publish(updated);
        }
        running.remove(lease);
    }

    private void publish(Map<String, Entry> updated) {
        if (jobs.values().stream().anyMatch(entry -> entry.persisted() && updated.get(entry.key) != entry)
                || updated.values().stream().anyMatch(entry -> entry.persisted() && jobs.get(entry.key) != entry))
            save(updated);
        jobs.clear();
        jobs.putAll(updated);
        revision++;
    }

    private static long after(long now, long delay) {
        return now + Math.min(delay, Long.MAX_VALUE - now);
    }

    private static long rebase(long time, long previous, long now) {
        return time == Long.MAX_VALUE ? time : after(now, Math.max(0L, time - previous));
    }

    private void restore() {
        Map<String, Entry> restored = new LinkedHashMap<>();
        try {
            FileDescriptor descriptor = Os.open(state.getPath(),
                OsConstants.O_RDONLY | OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW | OsConstants.O_NONBLOCK, 0);
            try (DataInputStream input = new DataInputStream(new BufferedInputStream(new FileInputStream(descriptor)))) {
                StructStat file = Os.fstat(descriptor);
                if (!OsConstants.S_ISREG(file.st_mode) || file.st_size > MAX_STATE_BYTES || input.readInt() != FORMAT)
                    throw new IOException("Unrecognized job state format");
                int count = input.readInt();
                if (count < 0 || count > MAX_JOBS) throw new IOException("Invalid persisted job count");
                long now = SystemClock.elapsedRealtime(), wall = System.currentTimeMillis();
                for (int i = 0; i < count; i++) {
                    String[] fields = new String[FIELD_COUNT];
                    for (int field = 0; field < fields.length; field++) fields[field] = input.readUTF();
                    Entry entry = new Entry(fields, now);
                    long readyAt = input.readLong(), deadlineAt = input.readLong();
                    entry.retries = input.readInt();
                    if (!entry.persisted() || readyAt < 0 || deadlineAt < 0 || entry.retries < 0 || entry.retries > 20
                            || restored.put(entry.key, entry) != null) throw new IOException("Invalid persisted job state");
                    entry.readyAt = rebase(readyAt, wall, now);
                    entry.deadlineAt = rebase(deadlineAt, wall, now);
                }
                if (input.read() != -1) throw new IOException("Trailing job state data");
            } finally {
                if (descriptor.valid()) Os.close(descriptor);
            }
            jobs.putAll(restored);
        } catch (ErrnoException error) {
            if (error.errno != OsConstants.ENOENT) Log.w("StoneJobs", "Cannot read persisted jobs", error);
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException error) {
            Log.w("StoneJobs", "Ignoring invalid persisted jobs", error);
        }
    }

    private void save(Map<String, Entry> updated) {
        File pending = null;
        try {
            pending = File.createTempFile(".stone-jobs-", ".tmp", state.getParentFile());
            FileDescriptor descriptor = Os.open(pending.getPath(), OsConstants.O_WRONLY | OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW, 0);
            try (DataOutputStream output = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(descriptor)))) {
                output.writeInt(FORMAT);
                output.writeInt((int) updated.values().stream().filter(Entry::persisted).count());
                long now = SystemClock.elapsedRealtime(), wall = System.currentTimeMillis();
                for (Entry entry : updated.values()) {
                    if (!entry.persisted()) continue;
                    for (String field : entry.fields) output.writeUTF(field);
                    output.writeLong(rebase(entry.readyAt, now, wall));
                    output.writeLong(rebase(entry.deadlineAt, now, wall));
                    output.writeInt(entry.retries);
                }
                output.flush();
                descriptor.sync();
            } finally {
                if (descriptor.valid()) Os.close(descriptor);
            }
            Os.rename(pending.getPath(), state.getPath());
        } catch (IOException | ErrnoException error) {
            throw new IllegalStateException("Cannot save persisted jobs", error);
        } finally {
            if (pending != null) pending.delete();
        }
    }
}
