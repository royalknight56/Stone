package com.trebledot.stone.runtime;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import dalvik.system.PathClassLoader;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The selected WebView package and its manifest-declared static libraries from the Android image. */
final class ImageWebView {
    private static final File CONFIGURATION = new File("/data/local/tmp/image-packages");
    final String name;
    final int uid;
    private final Object parsed;
    private final String[] sharedApks;
    private final Object loaded; // ActivityThread holds this LoadedApk weakly.

    private ImageWebView(Object parsed, String name, int uid, String[] sharedApks, Object loaded) {
        this.parsed = parsed;
        this.name = name;
        this.uid = uid;
        this.sharedApks = sharedApks;
        this.loaded = loaded;
    }

    static ImageWebView fromImage(Object parser, Object thread, String appName) throws Exception {
        if (!CONFIGURATION.isFile()) return null;
        List<String> paths = Files.readAllLines(CONFIGURATION.toPath());
        if (paths.isEmpty()) throw new IllegalStateException("No WebView provider in the image package configuration");
        ImagePackage provider = new ImagePackage(parser, paths.get(0), appName);
        PackageInfo providerInfo = provider.info;
        if (providerInfo.applicationInfo.metaData == null
                || providerInfo.applicationInfo.metaData.getString("com.android.webview.WebViewLibrary") == null)
            throw new IllegalArgumentException("Image package does not declare a WebView library: " + providerInfo.packageName);

        Map<String, ImagePackage> libraries = new HashMap<>();
        for (String path : paths.subList(1, paths.size())) {
            ImagePackage library = new ImagePackage(parser, path, appName);
            String name = (String) library.parsed.getClass().getField("staticSharedLibName").get(library.parsed);
            long version = library.parsed.getClass().getField("staticSharedLibVersion").getLong(library.parsed);
            if (name == null) throw new IllegalArgumentException("Image package does not declare a static library: " + path);
            String key = name + "@" + version;
            if (libraries.putIfAbsent(key, library) != null)
                throw new IllegalArgumentException("Duplicate image static library: " + key);
        }
        Set<ImagePackage> dependencies = new LinkedHashSet<>();
        resolveLibraries(provider, libraries, dependencies, new HashSet<>());
        String[] sharedApks = dependencies.stream().map(dependency -> dependency.path).toArray(String[]::new);
        List<String> nativePaths = new ArrayList<>();
        nativePaths.add(provider.nativeDirectory());
        for (ImagePackage dependency : dependencies) nativePaths.add(dependency.nativeDirectory());

        Object web = provider.parsed;
        ApplicationInfo app = (ApplicationInfo) web.getClass().getField("applicationInfo").get(web);
        app.uid = 10001;
        app.sourceDir = app.publicSourceDir = provider.path;
        app.nativeLibraryDir = provider.nativeDirectory();
        app.sharedLibraryFiles = sharedApks.length == 0 ? null : sharedApks;
        Class<?> compatibility = Class.forName("android.content.res.CompatibilityInfo");
        Object loaded = thread.getClass().getMethod("getPackageInfoNoCheck", ApplicationInfo.class, compatibility)
            .invoke(thread, app, compatibility.getField("DEFAULT_COMPATIBILITY_INFO").get(null));
        List<String> codePaths = new ArrayList<>();
        codePaths.add(provider.path);
        for (String path : sharedApks) codePaths.add(path);
        ClassLoader loader = new PathClassLoader(String.join(":", codePaths), String.join(":", nativePaths),
            ClassLoader.getSystemClassLoader().getParent());
        for (String key : new String[]{"mClassLoader", "mDefaultClassLoader"}) {
            Field field = loaded.getClass().getDeclaredField(key);
            field.setAccessible(true);
            field.set(loaded, loader);
        }
        return new ImageWebView(web, providerInfo.packageName, app.uid, sharedApks, loaded);
    }

    private static void resolveLibraries(ImagePackage requiring, Map<String, ImagePackage> libraries,
            Set<ImagePackage> resolved, Set<ImagePackage> resolving) throws Exception {
        Object pkg = requiring.parsed;
        List<?> names = (List<?>) pkg.getClass().getField("usesStaticLibraries").get(pkg);
        if (names == null || names.isEmpty()) return;
        if (!resolving.add(requiring)) throw new IllegalArgumentException("Circular static library dependency: " + requiring.path);
        long[] versions = (long[]) pkg.getClass().getField("usesStaticLibrariesVersions").get(pkg);
        String[][] digests = (String[][]) pkg.getClass().getField("usesStaticLibrariesCertDigests").get(pkg);
        for (int i = 0; i < names.size(); ++i) {
            String key = names.get(i) + "@" + versions[i];
            ImagePackage library = libraries.get(key);
            if (library == null) throw new IllegalArgumentException("Missing image static library " + key + " for " + requiring.path);
            if (!signersMatch(library.info.signingInfo, digests[i]))
                throw new SecurityException("Image static library signer mismatch: " + key);
            if (resolving.contains(library))
                throw new IllegalArgumentException("Circular static library dependency: " + library.path);
            if (resolved.add(library)) resolveLibraries(library, libraries, resolved, resolving);
        }
        resolving.remove(requiring);
    }

    private static boolean signersMatch(SigningInfo signing, String[] expected) throws Exception {
        if (signing == null || expected == null || expected.length == 0) return false;
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        Set<String> declared = new HashSet<>();
        for (String digest : expected) declared.add(digest.toLowerCase(Locale.ROOT));
        if (signing.hasMultipleSigners()) {
            Set<String> current = new HashSet<>();
            for (Signature signature : signing.getApkContentsSigners()) current.add(digest(sha256, signature));
            return expected.length == current.size() && declared.equals(current);
        }
        if (expected.length != 1) return false;
        for (Signature signature : signing.getSigningCertificateHistory())
            if (declared.contains(digest(sha256, signature))) return true;
        return false;
    }

    private static String digest(MessageDigest sha256, Signature signature) {
        StringBuilder hex = new StringBuilder(64);
        for (byte value : sha256.digest(signature.toByteArray()))
            hex.append(Character.forDigit((value & 255) >> 4, 16)).append(Character.forDigit(value & 15, 16));
        return hex.toString();
    }

    PackageInfo info(int flags) throws ReflectiveOperationException {
        PackageInfo result = ApkWindow.generateInfo(parsed, flags, Set.of());
        result.applicationInfo.sharedLibraryFiles = sharedApks.length == 0 ? null : sharedApks.clone();
        return result;
    }

    ClassLoader loader() throws ReflectiveOperationException {
        return (ClassLoader) loaded.getClass().getMethod("getClassLoader").invoke(loaded);
    }

    ServiceInfo isolatedService(String className) throws ReflectiveOperationException {
        PackageInfo packageInfo = info(PackageManager.GET_SERVICES | PackageManager.GET_META_DATA
            | PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
        if (packageInfo.services == null) return null;
        int isolatedExternal = ServiceInfo.FLAG_ISOLATED_PROCESS | ServiceInfo.FLAG_EXTERNAL_SERVICE;
        for (ServiceInfo service : packageInfo.services) {
            if (className.equals(service.name) && service.exported && service.enabled && service.permission == null
                    && (service.flags & isolatedExternal) == isolatedExternal) return service;
        }
        return null;
    }

    Object call(Method method) throws ReflectiveOperationException {
        switch (method.getName()) {
            case "waitForAndGetProvider":
                // This host has no shared WebView RELRO. Android supports private relocations.
                return method.getReturnType().getConstructor(PackageInfo.class, int.class)
                    .newInstance(info(PackageManager.GET_META_DATA | PackageManager.GET_SIGNATURES), 3);
            case "getCurrentWebViewPackage": return info(PackageManager.GET_META_DATA);
            case "getCurrentWebViewPackageName": return name;
            default: throw new UnsupportedOperationException(method.toString());
        }
    }

    private static final class ImagePackage {
        final String path;
        final Object parsed;
        final PackageInfo info;

        ImagePackage(Object parser, String path, String appName) throws Exception {
            this.path = path;
            parsed = parser.getClass().getMethod("parsePackage", File.class, int.class)
                .invoke(parser, new File(path), 0);
            parser.getClass().getMethod("collectCertificates", parsed.getClass(), boolean.class)
                .invoke(null, parsed, false);
            info = ApkWindow.generateInfo(parsed, PackageManager.GET_META_DATA | PackageManager.GET_SIGNING_CERTIFICATES, Set.of());
            if (appName.equals(info.packageName))
                throw new IllegalArgumentException("APK conflicts with an image package: " + appName);
        }

        String nativeDirectory() {
            return new File(path).getParent() + "/lib/arm64";
        }
    }
}
