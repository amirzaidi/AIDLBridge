package amirz.aidlbridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.text.TextUtils;
import android.util.Log;

import java.util.HashSet;
import java.util.Set;

import rikka.shizuku.ShizukuBinderWrapper;

class BridgeImpl extends IBridge.Stub {
    private static final String TAG = "BridgeImpl";
    private static final String GOOGLE_PACKAGE = "com.google.android.googlequicksearchbox";
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final long RETRY_DELAY_MS = 500L;
    // Give Shizuku a short window to deliver its binder, then fall back to direct binding.
    private static final int BINDER_WAIT_RETRIES = 10; // 5 seconds
    // Keep waiting while the user grants Shizuku permission.
    private static final int PERMISSION_WAIT_RETRIES = 120; // 60 seconds

    private final Context mContext;
    private final String mPackage;
    private final Uri mCaller;
    private final Intent mIntent;
    private final Set<ServiceConnection> mConnections = new HashSet<>();
    private final Set<PendingBind> mPendingBinds = new HashSet<>();
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    BridgeImpl(Context context, Intent intent) {
        mContext = context;

        Uri caller = intent.getData();
        String authority = caller.getEncodedAuthority();
        mPackage = TextUtils.isEmpty(authority) ? "" : authority.split(":")[0];
        mCaller = caller;

        mIntent = intent.cloneFilter();
        mIntent.setPackage(GOOGLE_PACKAGE);
    }

    String getPackage() {
        return mPackage;
    }

    private Intent createGoogleIntent(boolean useShizuku) {
        Intent intent = mIntent.cloneFilter();
        intent.setPackage(GOOGLE_PACKAGE);
        /*
         * New Google App versions check the ApplicationInfo flags of the package in the
         * intent authority. com.android.shell is a system app and belongs to UID 2000, so
         * Shizuku's shell process passes that check. Without Shizuku, keep the old behavior
         * for older Google App versions.
         */
        String auth = useShizuku
                ? SHELL_PACKAGE + ":" + ShizukuCompat.SHELL_UID
                : mContext.getPackageName() + ":" + Process.myUid();
        intent.setData(mCaller.buildUpon().encodedAuthority(auth).build());
        return intent;
    }

    @Override
    public void bindService(final IBridgeCallback cb, int flags) {
        Log.e(TAG, "Connect request from " + getPackage());
        PendingBind pending = new PendingBind(cb, flags);
        mPendingBinds.add(pending);
        pending.run();
    }

    private void connectGoogleApp(final IBridgeCallback cb, int flags, final boolean useShizuku) {
        Log.e(TAG, "Binding Google app via " + (useShizuku ? "Shizuku shell proxy" : "direct"));
        Intent intent = createGoogleIntent(useShizuku);

        ServiceConnection connection = new ServiceConnection() {
            private boolean mConnected;

            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                if (!mConnected) {
                    mConnected = true;
                    Log.e(TAG, "Connected for " + mPackage);
                    try {
                        /*
                         * Route transactions through Shizuku's server process so Google App
                         * sees Binder.getCallingUid() == 2000, matching the shell authority.
                         */
                        IBinder proxy = useShizuku ? new ShizukuBinderWrapper(service) : service;
                        cb.onServiceConnected(name, new TransactProxy(proxy));
                    } catch (RemoteException e) {
                        e.printStackTrace();
                    }
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                if (mConnected) {
                    mConnected = false;
                    Log.e(TAG, "Disconnected for " + mPackage);
                    try {
                        cb.onServiceDisconnected(name);
                    } catch (RemoteException e) {
                        e.printStackTrace();
                    }
                }
            }
        };

        if (mContext.bindService(intent, connection, flags)) {
            mConnections.add(connection);
        }
    }

    /**
     * Delays the Google App bind until Shizuku is ready, so the authority matches the
     * actual sender of the binder transaction. Falls back to the old direct connection
     * when Shizuku is unavailable (for example on older Google App versions).
     */
    private class PendingBind implements Runnable {
        private final IBridgeCallback mCallback;
        private final int mFlags;
        private int mAttempts;
        private boolean mCancelled;

        PendingBind(IBridgeCallback callback, int flags) {
            mCallback = callback;
            mFlags = flags;
        }

        void cancel() {
            mCancelled = true;
            mHandler.removeCallbacks(this);
        }

        @Override
        public void run() {
            if (mCancelled) {
                return;
            }
            if (!ShizukuCompat.hasBinder()) {
                if (mAttempts++ < BINDER_WAIT_RETRIES) {
                    mHandler.postDelayed(this, RETRY_DELAY_MS);
                    return;
                }
                finish(false, "Shizuku binder not available");
                return;
            }
            if (!ShizukuCompat.isReady()) {
                ShizukuCompat.requestPermissionIfNeeded();
                if (mAttempts++ < PERMISSION_WAIT_RETRIES) {
                    mHandler.postDelayed(this, RETRY_DELAY_MS);
                    return;
                }
                finish(false, "Shizuku permission not granted");
                return;
            }
            finish(true, null);
        }

        private void finish(boolean useShizuku, String reason) {
            mCancelled = true;
            mPendingBinds.remove(this);
            if (reason != null) {
                Log.w(TAG, reason + "; using direct connection");
            }
            connectGoogleApp(mCallback, mFlags, useShizuku);
        }
    }

    void disconnect() {
        Log.e(TAG, "Disconnect " + mPackage + " with " + mConnections.size() + " connections");
        for (PendingBind pending : mPendingBinds) {
            pending.cancel();
        }
        mPendingBinds.clear();
        for (ServiceConnection connection : mConnections) {
            mContext.unbindService(connection);
            connection.onServiceDisconnected(null);
        }
        mConnections.clear();
    }
}
