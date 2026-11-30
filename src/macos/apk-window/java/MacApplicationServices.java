package com.trebledot.stone.runtime;

import android.accounts.Account;
import android.accounts.AuthenticatorDescription;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.IBinder;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;

/** Framework services whose scope is the current APK and its private data. */
final class MacApplicationServices {
    private volatile ApplicationInfo application;

    void bind(ApplicationInfo application) {
        this.application = application;
    }

    void install(Map<String, IBinder> services) throws ReflectiveOperationException {
        services.put(Context.APP_OPS_SERVICE, ArtServices.service("com.android.internal.app.IAppOpsService", this::appOps));
        services.put("legacy_permission", ArtServices.service("android.permission.ILegacyPermissionManager", this::legacyPermissions));
        services.put(Context.STORAGE_STATS_SERVICE, ArtServices.service("android.app.usage.IStorageStatsManager", this::storageStats));
        services.put(Context.ACCOUNT_SERVICE, ArtServices.service("android.accounts.IAccountManager", this::accounts));
    }

    private boolean owns(Object name, Object uid) {
        ApplicationInfo current = application;
        return current != null && current.packageName.equals(name) && (int) uid == current.uid;
    }

    private void ownPackage(Object name) {
        ApplicationInfo current = application;
        if (current == null || !current.packageName.equals(name))
            throw new SecurityException("Service access is restricted to the current APK");
    }

    private Object appOps(Object instance, Method call, Object[] args) throws ReflectiveOperationException {
        switch (call.getName()) {
            case "checkPackage": return owns(args[1], args[0]) ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_ERRORED;
            case "checkOperation":
            case "checkOperationRaw":
                return owns(args[2], args[1]) ? AppOpsManager.MODE_IGNORED : AppOpsManager.MODE_ERRORED;
            case "checkOperationForDevice":
            case "checkOperationRawForDevice":
                return owns(args[2], args[1]) && (int) args[4] == Context.DEVICE_ID_DEFAULT
                    ? AppOpsManager.MODE_IGNORED : AppOpsManager.MODE_ERRORED;
            case "noteOperation":
            case "noteOperationForDevice": {
                int mode = owns(args[2], args[1]) && (call.getName().equals("noteOperation") || (int) args[4] == Context.DEVICE_ID_DEFAULT)
                    ? AppOpsManager.MODE_IGNORED : AppOpsManager.MODE_ERRORED;
                return call.getReturnType().getConstructor(int.class, int.class, String.class, String.class)
                    .newInstance(mode, args[0], args[3], args[2]);
            }
            default: throw new UnsupportedOperationException(call.toString());
        }
    }

    private Object legacyPermissions(Object instance, Method call, Object[] args) {
        switch (call.getName()) {
            case "checkDeviceIdentifierAccess":
            case "checkPhoneNumberAccess": return PackageManager.PERMISSION_DENIED;
            default: throw new SecurityException("Carrier and device permissions cannot be granted by APKs");
        }
    }

    private Object storageStats(Object instance, Method call, Object[] args) throws Exception {
        switch (call.getName()) {
            case "isQuotaSupported":
            case "isReservedSupported":
                ownPackage(args[1]);
                return false;
            case "getTotalBytes":
            case "getFreeBytes": {
                ownPackage(args[1]);
                defaultVolume(args[0]);
                File root = new File(application.dataDir);
                if (call.getName().equals("getTotalBytes")) return root.getTotalSpace();
                return root.getUsableSpace();
            }
            case "queryStatsForPackage":
                ownPackage(args[3]);
                ownPackage(args[1]);
                localUser(args[2]);
                defaultVolume(args[0]);
                return packageStats(call);
            case "queryStatsForUid":
                if (!owns(args[2], args[1])) throw new SecurityException("Storage stats are restricted to the current UID");
                defaultVolume(args[0]);
                return packageStats(call);
            case "queryStatsForUser":
            case "queryExternalStatsForUser":
            case "getCacheBytes":
                throw new SecurityException("System-wide storage statistics are unavailable");
            default: throw new UnsupportedOperationException(call.toString());
        }
    }

    private Object packageStats(Method call) throws Exception {
        long[] data = stats();
        long apk = new File(application.sourceDir).length();
        Class<?> type = call.getReturnType();
        Object result = type.getConstructor().newInstance();
        type.getField("codeBytes").setLong(result, apk);
        type.getField("apkBytes").setLong(result, apk);
        type.getField("dataBytes").setLong(result, data[0]);
        type.getField("cacheBytes").setLong(result, data[1]);
        return result;
    }

    private long[] stats() throws IOException {
        Path root = new File(application.dataDir).toPath();
        Path cache = root.resolve("cache"), codeCache = root.resolve("code_cache");
        long[] total = new long[2];
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) {
                    total[0] += attributes.size();
                    if (path.startsWith(cache) || path.startsWith(codeCache)) total[1] += attributes.size();
                }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path path, IOException error) throws IOException {
                if (error instanceof java.nio.file.NoSuchFileException) return FileVisitResult.CONTINUE;
                throw error;
            }
        });
        return total;
    }

    private static void defaultVolume(Object uuid) {
        if (uuid != null) throw new IllegalArgumentException("No such Stone storage volume: " + uuid);
    }

    private static void localUser(Object user) {
        if ((int) user != 0) throw new SecurityException("Only the local Android user is available");
    }

    private Object accounts(Object instance, Method call, Object[] args) {
        // This session has no system account store or authenticator processes.
        switch (call.getName()) {
            case "getAccountsAsUser": localUser(args[1]); ownPackage(args[2]); return new Account[0];
            case "getAccountsForPackage": ownPackage(args[2]); return new Account[0];
            case "getAccountsByTypeForPackage": ownPackage(args[2]); return new Account[0];
            case "getAuthenticatorTypes": localUser(args[0]); return new AuthenticatorDescription[0];
            case "onAccountAccessed": return null; // There are no accounts for access tracking.
            default: throw new UnsupportedOperationException(call.toString());
        }
    }
}
