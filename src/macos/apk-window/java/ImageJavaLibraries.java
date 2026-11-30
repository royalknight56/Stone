package com.trebledot.stone.runtime;

import android.content.pm.ApplicationInfo;
import android.content.pm.SharedLibraryInfo;
import android.content.pm.VersionedPackage;
import android.os.Build;
import android.util.Xml;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

/** Java built-in shared libraries declared by the mounted Android image. */
final class ImageJavaLibraries {
    private static final List<String> PARTITIONS = List.of("system", "vendor", "odm", "product", "system_ext");

    private ImageJavaLibraries() {}

    static void apply(Object parsedPackage, ApplicationInfo info) throws Exception {
        // These are the required and optional <uses-library> lists from PackageParser.
        List<?> required = (List<?>) parsedPackage.getClass().getField("usesLibraries").get(parsedPackage);
        List<?> optional = (List<?>) parsedPackage.getClass().getField("usesOptionalLibraries").get(parsedPackage);
        if ((required == null || required.isEmpty()) && (optional == null || optional.isEmpty())) return;

        Map<String, Definition> definitions = new HashMap<>();
        for (String partition : PARTITIONS) {
            readDirectory(new File("/" + partition + "/etc/sysconfig"), definitions);
            readDirectory(new File("/" + partition + "/etc/permissions"), definitions);
        }
        File[] modules = new File("/apex").listFiles(file -> file.isDirectory() && !file.getName().contains("@"));
        if (modules != null) {
            Arrays.sort(modules);
            for (File module : modules) readDirectory(new File(module, "etc/permissions"), definitions);
        }

        Resolver resolver = new Resolver(definitions);
        List<SharedLibraryInfo> libraries = new ArrayList<>();
        Set<String> imageFiles = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>();
        if (required != null) for (Object name : required) names.add((String) name);
        if (optional != null) for (Object name : optional) names.add((String) name);
        for (String name : names) {
            try {
                Library library = resolver.resolve(name);
                if (library.info != null) libraries.add(library.info);
                imageFiles.addAll(library.paths);
            } catch (MissingLibrary error) {
                if (required != null && required.contains(name))
                    throw new IllegalStateException("Required Android Java shared library " + name + " is unavailable", error);
            }
        }
        if (!libraries.isEmpty()) {
            String[] libraryFiles = imageFiles.toArray(new String[0]);
            ApplicationInfo.class.getField("sharedLibraryInfos").set(info, libraries);
            info.sharedLibraryFiles = libraryFiles;
            // PackageParser uses these fields for GET_SHARED_LIBRARY_FILES queries.
            parsedPackage.getClass().getField("usesLibraryInfos").set(parsedPackage, libraries);
            parsedPackage.getClass().getField("usesLibraryFiles").set(parsedPackage, libraryFiles);
        }
    }

    private static void readDirectory(File directory, Map<String, Definition> definitions)
            throws IOException, XmlPullParserException {
        File[] files = directory.listFiles(file -> file.isFile() && file.getName().endsWith(".xml"));
        if (files == null) return;
        // Android SystemConfig gives platform.xml precedence within a permissions directory.
        Arrays.sort(files, Comparator.<File, Boolean>comparing(file -> file.getName().equals("platform.xml"))
            .thenComparing(File::getName));
        for (File file : files) {
            try (FileInputStream input = new FileInputStream(file)) {
                XmlPullParser parser = Xml.newPullParser();
                parser.setInput(input, null);
                if (parser.nextTag() != XmlPullParser.START_TAG
                        || !("permissions".equals(parser.getName()) || "config".equals(parser.getName()))) continue;
                for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                    if (event != XmlPullParser.START_TAG || parser.getDepth() != 2) continue;
                    String tag = parser.getName();
                    if (!"library".equals(tag) && !"apex-library".equals(tag)) continue;
                    String name = parser.getAttributeValue(null, "name");
                    String filename = parser.getAttributeValue(null, "file");
                    if (name == null || filename == null || !eligible(parser)) continue;
                    File jar = imageJar(filename);
                    if (jar == null) continue;
                    String dependencies = parser.getAttributeValue(null, "dependency");
                    String since = parser.getAttributeValue(null, "on-bootclasspath-since");
                    String before = parser.getAttributeValue(null, "on-bootclasspath-before");
                    boolean boot = (since != null && compareSdk(since) >= 0)
                        || (before != null && compareSdk(before) < 0);
                    definitions.put(name, new Definition(jar.getPath(), boot,
                        dependencies == null || dependencies.isEmpty() ? List.of() : List.of(dependencies.split(":"))));
                }
            }
        }
    }

    private static boolean eligible(XmlPullParser parser) {
        String minimum = parser.getAttributeValue(null, "min-device-sdk");
        String maximum = parser.getAttributeValue(null, "max-device-sdk");
        return (minimum == null || compareSdk(minimum) >= 0) && (maximum == null || compareSdk(maximum) <= 0);
    }

    private static int compareSdk(String sdk) {
        try {
            return Integer.compare(Build.VERSION.SDK_INT, Integer.parseInt(sdk));
        } catch (NumberFormatException codename) {
            // Release SDKs precede active preview codenames in SystemConfig.
            return "REL".equals(Build.VERSION.CODENAME) ? -1 : Build.VERSION.CODENAME.compareTo(sdk);
        }
    }

    private static File imageJar(String filename) throws IOException {
        if (!filename.startsWith("/") || !filename.endsWith(".jar")) return null;
        File jar = new File(filename).getCanonicalFile();
        String[] parts = jar.getPath().split("/");
        boolean platformJar = parts.length == 4 && PARTITIONS.contains(parts[1]) && parts[2].equals("framework");
        boolean apexJar = parts.length == 5 && parts[1].equals("apex") && parts[3].equals("javalib");
        return (platformJar || apexJar) && jar.getName().endsWith(".jar") && jar.isFile() ? jar : null;
    }

    private static final class Definition {
        final String path;
        final boolean onBootClasspath;
        final List<String> dependencies;

        Definition(String path, boolean onBootClasspath, List<String> dependencies) {
            this.path = path;
            this.onBootClasspath = onBootClasspath;
            this.dependencies = dependencies;
        }
    }

    private static final class Library {
        final SharedLibraryInfo info;
        final Set<String> paths;

        Library(SharedLibraryInfo info, Set<String> paths) {
            this.info = info;
            this.paths = paths;
        }
    }

    private static final class MissingLibrary extends Exception {
        MissingLibrary(String name) { super("No Java shared library named " + name); }
    }

    private static final class Resolver {
        private static final Library BOOT = new Library(null, Collections.emptySet());
        final Map<String, Definition> definitions;
        final Map<String, Library> resolved = new HashMap<>();
        final Set<String> resolving = new HashSet<>();
        final Set<String> bootJars = new HashSet<>(Arrays.asList(System.getProperty("java.boot.class.path", "").split(":")));
        final Constructor<SharedLibraryInfo> constructor = SharedLibraryInfo.class.getConstructor(String.class, String.class,
            List.class, String.class, long.class, int.class, VersionedPackage.class, List.class, List.class, boolean.class);

        Resolver(Map<String, Definition> definitions) throws NoSuchMethodException {
            this.definitions = definitions;
        }

        Library resolve(String name) throws ReflectiveOperationException, MissingLibrary {
            Library previous = resolved.get(name);
            if (previous != null) return previous;
            Definition definition = definitions.get(name);
            if (definition == null) throw new MissingLibrary(name);
            if (definition.onBootClasspath || bootJars.contains(definition.path)) return BOOT;
            if (!resolving.add(name)) throw new IllegalStateException("Cyclic Android Java shared library dependency: " + name);
            try {
                List<SharedLibraryInfo> dependencies = new ArrayList<>();
                Set<String> paths = new LinkedHashSet<>();
                paths.add(definition.path);
                for (String dependency : definition.dependencies) {
                    Library library = resolve(dependency);
                    if (library.info != null) dependencies.add(library.info);
                    paths.addAll(library.paths);
                }
                SharedLibraryInfo info = constructor.newInstance(definition.path, null, null, name,
                    (long) SharedLibraryInfo.VERSION_UNDEFINED, SharedLibraryInfo.TYPE_BUILTIN,
                    new VersionedPackage("android", 0L), List.of(), dependencies, false);
                Library library = new Library(info, paths);
                resolved.put(name, library);
                return library;
            } finally {
                resolving.remove(name);
            }
        }
    }
}
