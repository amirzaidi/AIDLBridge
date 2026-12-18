package amirz.aidlbridge;

import android.content.pm.PackageManager;
import android.util.Log;

import rikka.shizuku.Shizuku;

/**
 * Small wrapper around the Shizuku API.
 *
 * AIDL Bridge uses Shizuku to issue binder transactions as the ADB shell user (UID 2000).
 * The shell package (com.android.shell) is a system app, which is required by newer
 * Google App versions before they accept overlay connections.
 */
final class ShizukuCompat {
    private static final String TAG = "ShizukuCompat";
    static final int SHELL_UID = 2000;
    private static final int REQUEST_CODE = 1001;

    private static boolean sInitialized;
    private static boolean sPermissionRequested;

    private ShizukuCompat() {
    }

    static void init() {
        if (sInitialized) {
            return;
        }
        sInitialized = true;

        Shizuku.addBinderReceivedListenerSticky(new Shizuku.OnBinderReceivedListener() {
            @Override
            public void onBinderReceived() {
                Log.e(TAG, "Shizuku binder received");
                requestPermissionIfNeeded();
            }
        });
        Shizuku.addBinderDeadListener(new Shizuku.OnBinderDeadListener() {
            @Override
            public void onBinderDead() {
                Log.e(TAG, "Shizuku binder dead");
            }
        });
        Shizuku.addRequestPermissionResultListener(new Shizuku.OnRequestPermissionResultListener() {
            @Override
            public void onRequestPermissionResult(int requestCode, int grantResult) {
                Log.e(TAG, "Shizuku permission result for " + requestCode + ": " + grantResult);
            }
        });
    }

    /**
     * Returns whether the Shizuku binder has been received from the running Shizuku server.
     */
    static boolean hasBinder() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Shizuku is only usable here when it runs as ADB shell (not root), so transactions
     * are delivered from UID 2000, and after the user has granted AIDL Bridge permission.
     */
    static boolean isReady() {
        init();
        try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
                return false;
            }
            if (Shizuku.getUid() != SHELL_UID) {
                return false;
            }
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    static void requestPermissionIfNeeded() {
        init();
        try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
                return;
            }
            if (Shizuku.getUid() != SHELL_UID) {
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                return;
            }
            if (sPermissionRequested) {
                return;
            }
            sPermissionRequested = true;
            Shizuku.requestPermission(REQUEST_CODE);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to request Shizuku permission", t);
        }
    }
}
