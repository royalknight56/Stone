package com.trebledot.stone.runtime;

import android.app.UiModeManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.LocaleList;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.Properties;

/** Host defaults and this application's explicit Android UI overrides. */
public final class ArtConfiguration {
    private static LocaleList hostLocales = LocaleList.getEmptyLocaleList();
    private static boolean hostDark;
    private static LocaleList appLocales = LocaleList.getEmptyLocaleList();
    private static int appNight = -1;
    private static ArtPackage apk;
    private static int sequence = 1;
    private static final java.util.concurrent.atomic.AtomicInteger backgroundSaves = new java.util.concurrent.atomic.AtomicInteger();
    private ArtConfiguration() {}
    static void beginSave() { backgroundSaves.incrementAndGet(); }
    static void endSave() { backgroundSaves.decrementAndGet(); }
    static boolean hasPendingSave() { return backgroundSaves.get() != 0; }

    static synchronized void attachWindow(ArtPackage value) {
        Configuration config = current();
        hostLocales = config.getLocales().isEmpty() ? LocaleList.getDefault() : config.getLocales();
        hostDark = (config.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        apk = value;
        Properties preferences = new Properties();
        File file = preferences();
        if (file.isFile()) try (FileInputStream input = new FileInputStream(file)) {
            preferences.load(input);
            appLocales = LocaleList.forLanguageTags(preferences.getProperty("locales", ""));
            int night = Integer.parseInt(preferences.getProperty("night", "-1"));
            if (night == -1 || night == UiModeManager.MODE_NIGHT_AUTO || night == UiModeManager.MODE_NIGHT_NO || night == UiModeManager.MODE_NIGHT_YES)
                appNight = night;
        } catch (java.io.IOException | IllegalArgumentException error) {
            Log.w("StoneConfiguration", "Could not read application configuration", error);
        }
        apply(false);
    }

    static synchronized LocaleList systemLocales() { return hostLocales; }
    static synchronized LocaleList applicationLocales() { return appLocales; }
    static synchronized int systemNightMode() { return hostDark ? UiModeManager.MODE_NIGHT_YES : UiModeManager.MODE_NIGHT_NO; }
    static synchronized int applicationNightMode() { return appNight; }
    static Configuration current() { return new Configuration(Resources.getSystem().getConfiguration()); }
    static boolean resizableWindow() { return apk != null && apk.resizableWindow(); }

    static void setWindowGeometry(Configuration config, android.util.DisplayMetrics metrics,
                                  int width, int height, boolean resizable) throws ReflectiveOperationException {
        metrics.widthPixels = width;
        metrics.heightPixels = height;
        config.screenWidthDp = Math.max(1, (int) (width / metrics.density));
        config.screenHeightDp = Math.max(1, (int) (height / metrics.density));
        config.smallestScreenWidthDp = Math.min(config.screenWidthDp, config.screenHeightDp);
        config.orientation = width > height ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
        int layout = (Integer) Configuration.class.getMethod("resetScreenLayout", int.class).invoke(null, config.screenLayout);
        config.screenLayout = (Integer) Configuration.class.getMethod("reduceScreenLayout", int.class, int.class, int.class)
            .invoke(null, layout, Math.max(config.screenWidthDp, config.screenHeightDp), config.smallestScreenWidthDp);
        Object window = Configuration.class.getField("windowConfiguration").get(config);
        android.graphics.Rect bounds = new android.graphics.Rect(0, 0, width, height);
        for (String method : new String[]{"setBounds", "setAppBounds", "setMaxBounds"})
            window.getClass().getMethod(method, android.graphics.Rect.class).invoke(window, bounds);
        window.getClass().getMethod("setWindowingMode", int.class).invoke(window, resizable ? 5 : 1);
    }

    static synchronized void setApplicationLocales(LocaleList locales) {
        if (locales == null) throw new NullPointerException("locales");
        if (appLocales.equals(locales)) return;
        save(locales, appNight);
        appLocales = locales;
        apply(true);
    }

    static synchronized void setApplicationNightMode(int mode) {
        if (mode != -1 && mode != UiModeManager.MODE_NIGHT_AUTO && mode != UiModeManager.MODE_NIGHT_NO && mode != UiModeManager.MODE_NIGHT_YES)
            throw new IllegalArgumentException("Unsupported application night mode: " + mode);
        if (appNight == mode) return;
        save(appLocales, mode);
        appNight = mode;
        apply(true);
    }

    private static File preferences() { return new File(apk.applicationInfo.dataDir, ".stone-configuration.properties"); }
    private static void save(LocaleList locales, int night) {
        if (apk == null) return;
        Properties preferences = new Properties();
        preferences.setProperty("locales", locales.toLanguageTags());
        preferences.setProperty("night", Integer.toString(night));
        File file = preferences();
        File pending = new File(file.getPath() + ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(pending)) {
                preferences.store(output, "Stone application UI configuration");
                output.getFD().sync();
            }
            android.system.Os.rename(pending.getPath(), file.getPath());
        } catch (java.io.IOException | android.system.ErrnoException error) {
            throw new IllegalStateException("Could not save application configuration", error);
        } finally { pending.delete(); }
    }

    private static void apply(boolean dispatch) {
        java.util.ArrayList<java.util.Locale> ordered = new java.util.ArrayList<>();
        for (LocaleList source : new LocaleList[]{appLocales, hostLocales}) {
            for (int index = 0; index < source.size(); index++) {
                java.util.Locale locale = source.get(index);
                if (!ordered.contains(locale)) ordered.add(locale);
            }
        }
        LocaleList locales = new LocaleList(ordered.toArray(new java.util.Locale[0]));
        LocaleList.setDefault(locales);
        boolean dark = appNight == UiModeManager.MODE_NIGHT_YES
            || ((appNight == -1 || appNight == UiModeManager.MODE_NIGHT_AUTO) && hostDark);
        Configuration previous = current();
        Configuration config = new Configuration(previous);
        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
        metrics.setTo(Resources.getSystem().getDisplayMetrics());
        config.setLocales(locales);
        config.uiMode = (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
            | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        try { Configuration.class.getField("seq").setInt(config, ++sequence); }
        catch (ReflectiveOperationException error) { throw new IllegalStateException("Could not sequence ART configuration", error); }
        if (apk != null) try {
            Class<?> type = Class.forName("android.app.ResourcesManager");
            Object manager = type.getMethod("getInstance").invoke(null);
            Method update = type.getMethod("applyConfigurationToResources", Configuration.class,
                Class.forName("android.content.res.CompatibilityInfo"));
            update.invoke(manager, config, null);
            apk.resources.updateConfiguration(config, metrics);
        } catch (ReflectiveOperationException error) { throw new IllegalStateException("Could not apply ART configuration", error); }
        Resources.getSystem().updateConfiguration(config, metrics);
        if (apk != null) try { UiModeManager.class.getMethod("invalidateNightModeCache").invoke(null); }
        catch (NoSuchMethodException olderImage) { /* Earlier Android images have no night-mode Binder cache. */ }
        catch (ReflectiveOperationException error) { throw new IllegalStateException("Could not invalidate the ART night-mode cache", error); }
        if (dispatch && apk != null) ArtServices.activities.configurationChanged(config, previous.diff(config));
    }
}
