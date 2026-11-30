package com.trebledot.stone.runtime;

import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import java.lang.reflect.Field;

/** Prevents SurfaceView from allocating a SurfaceFlinger layer in the software window. */
final class ArtSurfaceViews {
    private ArtSurfaceViews() {}

    private static Field field(String name) throws ReflectiveOperationException {
        Field value = SurfaceView.class.getDeclaredField(name);
        value.setAccessible(true);
        return value;
    }

    static void suppressCompositor(View view) throws ReflectiveOperationException {
        if (view instanceof SurfaceView) {
            SurfaceView surface = (SurfaceView)view;
            field("mHaveFrame").setBoolean(surface,false);
            ViewTreeObserver observer = surface.getViewTreeObserver();
            observer.removeOnPreDrawListener((ViewTreeObserver.OnPreDrawListener)field("mDrawListener").get(surface));
            observer.removeOnScrollChangedListener((ViewTreeObserver.OnScrollChangedListener)field("mScrollChangedListener").get(surface));
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int at=0;at<group.getChildCount();++at) suppressCompositor(group.getChildAt(at));
        }
    }
}
