package com.atul977.motoapplockenhancer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.XposedBridge;

/**
 * Tracks Motorola App Lock enabled state, locked package lists, and live unlock status
 * inside SystemUI using direct ActivityManager binder IPC + IRemoteCallback notifications.
 */
final class AppLockStateTracker {
    private static final String AM_DESCRIPTOR = "android.app.IActivityManager";
    private static final String REMOTE_CB_DESCRIPTOR = "android.os.IRemoteCallback";
    private static final String SETTING_APP_LOCKER_ENABLED = "app_locker_enabled";

    // Verified against ActivityManagerService / IActivityManager$Stub$Proxy on Hello UI Android 17
    private static final int TX_GET_LOCKED_APPS = 291;
    private static final int TX_IS_UNLOCK_APP_LOCK = 297;
    private static final int TX_REGISTER_APP_LOCK_STATE = 298;

    private static final Method GET_SERVICE_METHOD;
    private static final Method USER_HANDLE_GET_IDENTIFIER;

    static {
        Method getService = null;
        Method getIdentifier = null;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            getService = sm.getMethod("getService", String.class);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
        try {
            getIdentifier = UserHandle.class.getMethod("getIdentifier");
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
        GET_SERVICE_METHOD = getService;
        USER_HANDLE_GET_IDENTIFIER = getIdentifier;
    }

    private final Runnable onStateChangedCallback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MotoAppLockTracker");
        t.setDaemon(true);
        return t;
    });

    private final ConcurrentHashMap<Integer, Set<String>> lockedAppsByUser = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> unlockStateCache = new ConcurrentHashMap<>();

    private volatile Context appContext;
    private volatile boolean initialized;
    private volatile boolean masterEnabled;
    private volatile IBinder activityBinder;
    private volatile Binder remoteCallbackBinder;
    private volatile boolean callbackRegistered;

    AppLockStateTracker(Runnable onStateChangedCallback) {
        this.onStateChangedCallback = onStateChangedCallback;
    }

    void ensureInitialized(Context context) {
        if (context == null) {
            return;
        }
        if (appContext == null) {
            Context app = context.getApplicationContext();
            appContext = app != null ? app : context;
        }
        if (initialized) {
            return;
        }
        synchronized (this) {
            if (initialized) {
                return;
            }
            initialized = true;
        }

        Context ctx = appContext;
        updateMasterEnabled(ctx);
        registerObservers(ctx);
        bgExecutor.execute(() -> {
            registerBinderCallback();
            refreshAllUsersLockedApps();
            refreshKnownUnlockStates();
            notifyChangedOnMain();
        });
    }

    private void registerObservers(Context ctx) {
        try {
            Uri uri = Settings.System.getUriFor(SETTING_APP_LOCKER_ENABLED);
            ctx.getContentResolver().registerContentObserver(
                    uri,
                    false,
                    new ContentObserver(mainHandler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            updateMasterEnabled(ctx);
                            scheduleFullRefresh();
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            filter.addAction("android.intent.action.USER_SWITCHED");
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        unlockStateCache.clear();
                    }
                    scheduleFullRefresh();
                }
            }, filter, Context.RECEIVER_EXPORTED);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private void registerBinderCallback() {
        IBinder am = getActivityBinder();
        if (am == null) {
            return;
        }
        if (remoteCallbackBinder == null) {
            remoteCallbackBinder = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                        throws android.os.RemoteException {
                    if (code == IBinder.FIRST_CALL_TRANSACTION) {
                        data.enforceInterface(REMOTE_CB_DESCRIPTOR);
                        if (data.readInt() != 0) {
                            Bundle.CREATOR.createFromParcel(data);
                        }
                        scheduleFullRefresh();
                        return true;
                    }
                    return super.onTransact(code, data, reply, flags);
                }
            };
        }

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AM_DESCRIPTOR);
            data.writeStrongBinder(remoteCallbackBinder);
            am.transact(TX_REGISTER_APP_LOCK_STATE, data, reply, 0);
            reply.readException();
            callbackRegistered = true;
        } catch (Throwable t) {
            callbackRegistered = false;
            XposedBridge.log(MainHook.TAG + ": registerAppLockState failed: " + t.getMessage());
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void scheduleFullRefresh() {
        bgExecutor.execute(() -> {
            if (!callbackRegistered) {
                registerBinderCallback();
            }
            Context ctx = appContext;
            if (ctx != null) {
                updateMasterEnabled(ctx);
            }
            refreshAllUsersLockedApps();
            refreshKnownUnlockStates();
            notifyChangedOnMain();
        });
    }

    private void updateMasterEnabled(Context ctx) {
        try {
            masterEnabled = Settings.System.getInt(
                    ctx.getContentResolver(), SETTING_APP_LOCKER_ENABLED, 0) == 1;
        } catch (Throwable t) {
            masterEnabled = false;
        }
    }

    private void refreshAllUsersLockedApps() {
        if (lockedAppsByUser.isEmpty()) {
            lockedAppsByUser.put(0, queryLockedApps(0));
            return;
        }
        for (Integer userId : lockedAppsByUser.keySet()) {
            if (userId != null) {
                lockedAppsByUser.put(userId, queryLockedApps(userId));
            }
        }
    }

    private void refreshKnownUnlockStates() {
        if (!masterEnabled) {
            unlockStateCache.clear();
            return;
        }
        Set<String> validKeys = new HashSet<>();
        for (ConcurrentHashMap.Entry<Integer, Set<String>> entry : lockedAppsByUser.entrySet()) {
            Integer userId = entry.getKey();
            Set<String> pkgs = entry.getValue();
            if (userId == null || pkgs == null) {
                continue;
            }
            for (String pkg : pkgs) {
                String key = cacheKey(userId, pkg);
                validKeys.add(key);
                unlockStateCache.put(key, queryIsUnlocked(userId, pkg));
            }
        }
        unlockStateCache.keySet().retainAll(validKeys);
    }

    private void notifyChangedOnMain() {
        if (onStateChangedCallback != null) {
            mainHandler.post(onStateChangedCallback);
        }
    }

    boolean shouldRedact(StatusBarNotification sbn) {
        if (!masterEnabled || sbn == null) {
            return false;
        }
        return shouldRedactPackage(sbn.getPackageName(), extractUserId(sbn));
    }

    boolean shouldRedactPackage(String packageName, int userId) {
        if (!masterEnabled || packageName == null || packageName.isEmpty()) {
            return false;
        }
        if ("com.android.systemui".equals(packageName)
                || "android".equals(packageName)
                || "com.motorola.motosecurecore".equals(packageName)) {
            return false;
        }
        int normalizedUserId = userId < 0 ? 0 : userId;
        Set<String> locked = lockedAppsByUser.get(normalizedUserId);
        if (locked == null) {
            locked = queryLockedApps(normalizedUserId);
            lockedAppsByUser.put(normalizedUserId, locked);
        }
        if (!locked.contains(packageName)) {
            return false;
        }
        String key = cacheKey(normalizedUserId, packageName);
        Boolean unlocked = unlockStateCache.get(key);
        if (unlocked == null) {
            unlocked = queryIsUnlocked(normalizedUserId, packageName);
            unlockStateCache.put(key, unlocked);
        }
        return !unlocked;
    }

    static int extractUserId(StatusBarNotification sbn) {
        if (sbn == null) {
            return 0;
        }
        try {
            UserHandle user = sbn.getUser();
            if (user != null && USER_HANDLE_GET_IDENTIFIER != null) {
                return (Integer) USER_HANDLE_GET_IDENTIFIER.invoke(user);
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    static int extractContextUserId(Context ctx) {
        if (ctx == null) {
            return 0;
        }
        try {
            Method m = Context.class.getMethod("getUserId");
            return (Integer) m.invoke(ctx);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private IBinder getActivityBinder() {
        IBinder current = activityBinder;
        if (current != null && current.pingBinder()) {
            return current;
        }
        if (GET_SERVICE_METHOD == null) {
            return null;
        }
        try {
            current = (IBinder) GET_SERVICE_METHOD.invoke(null, "activity");
            activityBinder = current;
            return current;
        } catch (Throwable t) {
            return null;
        }
    }

    private Set<String> queryLockedApps(int userId) {
        IBinder am = getActivityBinder();
        if (am == null) {
            return Collections.emptySet();
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AM_DESCRIPTOR);
            data.writeInt(userId);
            am.transact(TX_GET_LOCKED_APPS, data, reply, 0);
            reply.readException();
            List<String> list = reply.createStringArrayList();
            if (list == null || list.isEmpty()) {
                return Collections.emptySet();
            }
            return Collections.unmodifiableSet(new HashSet<>(list));
        } catch (Throwable t) {
            return Collections.emptySet();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean queryIsUnlocked(int userId, String packageName) {
        IBinder am = getActivityBinder();
        if (am == null) {
            return true;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AM_DESCRIPTOR);
            data.writeInt(userId);
            data.writeString(packageName);
            am.transact(TX_IS_UNLOCK_APP_LOCK, data, reply, 0);
            reply.readException();
            return reply.readBoolean();
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static String cacheKey(int userId, String pkg) {
        return userId + ":" + pkg;
    }
}
