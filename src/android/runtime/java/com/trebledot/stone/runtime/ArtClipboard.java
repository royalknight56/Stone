package com.trebledot.stone.runtime;

import android.content.ClipData;
import android.content.ClipDescription;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/** Application-local clipboard data and listener dispatch. */
final class ArtClipboard {
    private final String owner;
    private final int user;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<IBinder,IInterface> listeners = new LinkedHashMap<>();
    private ClipData primary;
    private long revision;

    ArtClipboard(String owner, int user) {
        this.owner = owner;
        this.user = user;
    }

    private static ClipData copy(ClipData value) {
        if (value == null) return null;
        if (value.getItemCount() != 1 || value.getItemAt(0).getText() == null
                || value.getItemAt(0).getUri() != null || value.getItemAt(0).getIntent() != null || value.getItemAt(0).getHtmlText() != null)
            throw new UnsupportedOperationException("Only a single plain-text clipboard item is connected");
        String text = value.getItemAt(0).getText().toString();
        CharSequence sourceLabel = value.getDescription().getLabel();
        String label = sourceLabel == null ? null : sourceLabel.toString();
        if (text.length() > 8192 || label != null && label.length() > 1024)
            throw new IllegalArgumentException("Clipboard text exceeds the supported size");
        ClipData result = ClipData.newPlainText(label,text);
        if (value.getDescription().getExtras() != null)
            result.getDescription().setExtras(value.getDescription().getExtras().deepCopy());
        return result;
    }
    private void changed() {
        revision++;
        for (IInterface listener : listeners.values().toArray(new IInterface[0])) main.post(() -> {
            synchronized (ArtClipboard.this) { if (listeners.get(listener.asBinder()) != listener) return; }
            try { Class.forName("android.content.IOnPrimaryClipChangedListener").getMethod("dispatchPrimaryClipChanged").invoke(listener); }
            catch (ReflectiveOperationException error) { Log.w("StoneClipboard","Clipboard listener failed",error); }
        });
    }
    synchronized long revision() { return revision; }
    synchronized String localTextSince(long previous) {
        return revision == previous || primary == null ? null : primary.getItemAt(0).getText().toString();
    }
    synchronized Object call(Object instance, Method method, Object[] args) throws Exception {
        String name = method.getName();
        if (name.equals("setPrimaryClipAsPackage") || name.equals("getPrimaryClipSource")
                || name.equals("areClipboardAccessNotificationsEnabledForUser") || name.equals("setClipboardAccessNotificationsEnabledForUser"))
            throw new SecurityException("Privileged clipboard policy is unavailable to applications");
        int offset = name.equals("setPrimaryClip") || name.equals("addPrimaryClipChangedListener") || name.equals("removePrimaryClipChangedListener") ? 1 : 0;
        if (args == null || args.length < offset + 4 || !owner.equals(args[offset]) || (Integer) args[offset+2] != user || (Integer) args[offset+3] != 0)
            throw new SecurityException("Clipboard caller, user or device does not match the application");
        switch (name) {
            case "setPrimaryClip":
                if (args[0] == null) throw new IllegalArgumentException("Missing clipboard data");
                primary = copy((ClipData) args[0]); changed(); return null;
            case "clearPrimaryClip": if (primary != null) { primary = null; changed(); } return null;
            case "getPrimaryClip": return copy(primary);
            case "getPrimaryClipDescription": return primary == null ? null : new ClipDescription(copy(primary).getDescription());
            case "hasPrimaryClip": return primary != null;
            case "hasClipboardText": return primary != null && primary.getItemAt(0).getText().length() != 0;
            case "addPrimaryClipChangedListener": {
                IInterface listener = (IInterface) args[0];
                if (!listeners.containsKey(listener.asBinder()) && listeners.size() >= 64) throw new IllegalStateException("Too many clipboard listeners");
                listeners.put(listener.asBinder(),listener); return null;
            }
            case "removePrimaryClipChangedListener": listeners.remove(((IInterface) args[0]).asBinder()); return null;
            default: throw new UnsupportedOperationException("ART clipboard service: " + name);
        }
    }
}
