package com.ermac.doomxr;

import android.app.Activity;
import android.view.Surface;

public final class GLES3JNILib {
    private GLES3JNILib() {
    }

    public static native long onCreate(Activity activity, Surface surface, String commandLineParams,
                                       boolean hasIWADs, boolean hasLauncher);

    public static native void onStart(long handle, Object callbackObject);

    public static native void onResume(long handle);

    public static native void onPause(long handle);

    public static native void onStop(long handle);

    public static native void requestMenuOpen(long handle);
    public static native void setMetaKeyboardEnabled(boolean enabled);

    public static native void onTextInput(long handle, String text);

    public static native void onTextKey(long handle, int key);

    public static native void onDestroy(long handle);

    public static native void onSurfaceCreated(long handle, Surface surface);

    public static native void onSurfaceChanged(long handle, Surface surface);

    public static native void onSurfaceDestroyed(long handle);

    public static native void prepareEnvironment(String path);
}
