package com.atul977.motoapplockenhancer;

import android.app.ActivityManager;
import android.app.PendingIntent;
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

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Tracks Motorola App Lock enabled state, locked package lists, live unlock status,
 * user configuration, foreground task switches (for relock timers / lock-on-exit),
 * and authenticated toggle requests from SettingsActivity inside SystemUI.
 */
final class AppLockStateTracker {
    private static final String AM_DESCRIPTOR = "android.app.IActivityManager";
    private static final String REMOTE_CB_DESCRIPTOR = "android.os.IRemoteCallback";
    private static final String SETTING_APP_LOCKER_ENABLED = "app_locker_enabled";
    private static final String TSC_IMPL_CLASS =
            "com.android.systemui.shared.system.TaskStackChangeListeners$Impl";

    // Verified against ActivityManagerService / IActivityManager$Stub$Proxy on Hello UI Android 17
    private static final int TX_GET_LOCKED_APPS = 291;
    private static final int TX_ADD_LOCKED_APPS = 292;
    private static final int TX_REMOVE_LOCKED_APPS = 293;
    private static final int TX_LOCK_APP_LOCK_BY_APP = 295;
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
    private final ConcurrentHashMap<String, Runnable> pendingRelockRunnables = new ConcurrentHashMap<>();

    private volatile Context appContext;
    private volatile boolean initialized;
    private volatile boolean taskHookInstalled;
    private volatile boolean masterEnabled;
    private volatile AppLockConfig config = AppLockConfig.defaults();
    private volatile IBinder activityBinder;
    private volatile Binder remoteCallbackBinder;
    private volatile boolean callbackRegistered;

    private final ExecutorService relockExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MotoAppLockRelock");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY + 1);
        return t;
    });

    AppLockStateTracker(Runnable onStateChangedCallback) {
        this.onStateChangedCallback = onStateChangedCallback;
    }

    AppLockConfig getConfig() {
        return config;
    }

    void installTaskListenerHook(ClassLoader cl) {
        if (taskHookInstalled) {
            return;
        }
        Class<?> implCls = XposedHelpers.findClassIfExists(TSC_IMPL_CLASS, cl);
        if (implCls == null) {
            XposedBridge.log(MainHook.TAG + ": " + TSC_IMPL_CLASS + " not found");
            return;
        }
        taskHookInstalled = true;
        XposedBridge.hookAllMethods(implCls, "onTaskMovedToFront", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                ActivityManager.RunningTaskInfo hint = null;
                if (param.args != null && param.args.length > 0
                        && param.args[0] instanceof ActivityManager.RunningTaskInfo) {
                    hint = (ActivityManager.RunningTaskInfo) param.args[0];
                }
                scheduleForegroundCheck(hint);
            }
        });
        XposedBridge.hookAllMethods(implCls, "onTaskStackChanged", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                scheduleForegroundCheck(null);
            }
        });
        XposedBridge.log(MainHook.TAG + ": relock task observer hooked (movedToFront + stackChanged)");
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
            config = AppLockConfig.loadRemote(ctx);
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
            ctx.getContentResolver().registerContentObserver(
                    AppLockConfig.CONFIG_URI,
                    false,
                    new ContentObserver(mainHandler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            scheduleConfigAndRefresh();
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
            filter.addAction(AppLockConfig.ACTION_CONFIG_CHANGED);
            filter.addAction(AppLockConfig.ACTION_SET_LOCKED_APPS);
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        cancelAllPendingRelocks();
                        unlockStateCache.clear();
                        scheduleFullRefresh();
                    } else if (AppLockConfig.ACTION_CONFIG_CHANGED.equals(action)) {
                        scheduleConfigAndRefresh();
                    } else if (AppLockConfig.ACTION_SET_LOCKED_APPS.equals(action)) {
                        handleSetLockedAppsRequest(intent);
                    } else {
                        scheduleFullRefresh();
                    }
                }
            }, filter, Context.RECEIVER_EXPORTED);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private void handleSetLockedAppsRequest(Intent intent) {
        try {
            PendingIntent pi = intent.getParcelableExtra(
                    AppLockConfig.EXTRA_CREATOR_PI, PendingIntent.class);
            if (pi == null || !AppLockConfig.MODULE_PKG.equals(pi.getCreatorPackage())) {
                XposedBridge.log(MainHook.TAG + ": rejected unauthorized setLockedApps broadcast");
                return;
            }
            String pkg = intent.getStringExtra(AppLockConfig.EXTRA_PACKAGE);
            if (pkg == null || pkg.isEmpty()) {
                return;
            }
            boolean locked = intent.getBooleanExtra(AppLockConfig.EXTRA_LOCKED, false);
            int userId = intent.getIntExtra(AppLockConfig.EXTRA_USER_ID, 0);
            bgExecutor.execute(() -> {
                if (locked) {
                    callModifyLockedApps(TX_ADD_LOCKED_APPS, pkg, userId);
                } else {
                    cancelPendingRelock(userId, pkg);
                    callModifyLockedApps(TX_REMOVE_LOCKED_APPS, pkg, userId);
                }
                refreshAllUsersLockedApps();
                refreshKnownUnlockStates();
                notifyChangedOnMain();
            });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private void scheduleForegroundCheck(ActivityManager.RunningTaskInfo hint) {
        if (!masterEnabled) {
            return;
        }
        long delayMs = config.getRelockDelayMs();
        if (delayMs < 0L) {
            return;
        }
        relockExecutor.execute(() -> evaluateForegroundAndRelock(hint, delayMs));
    }

    @SuppressWarnings("deprecation")
    private void evaluateForegroundAndRelock(ActivityManager.RunningTaskInfo hint, long delayMs) {
        try {
            if (!masterEnabled) {
                return;
            }
            ActivityManager.RunningTaskInfo top = null;
            Context ctx = appContext;
            if (ctx != null) {
                try {
                    ActivityManager am = ctx.getSystemService(ActivityManager.class);
                    if (am != null) {
                        List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
                        if (tasks != null && !tasks.isEmpty()) {
                            top = tasks.get(0);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (top == null) {
                top = hint;
            }
            if (top == null) {
                return;
            }

            String topPkg = null;
            if (top.topActivity != null) {
                topPkg = top.topActivity.getPackageName();
            } else if (top.baseActivity != null) {
                topPkg = top.baseActivity.getPackageName();
            }
            if (topPkg == null || topPkg.isEmpty()) {
                return;
            }
            // Do not interfere while Moto's own App Lock prompt or SystemUI overlay is on top.
            if ("com.motorola.motosecurecore".equals(topPkg)
                    || "com.android.systemui".equals(topPkg)
                    || "android".equals(topPkg)) {
                return;
            }
            int topUserId = 0;
            try {
                topUserId = XposedHelpers.getIntField(top, "userId");
            } catch (Throwable ignored) {
            }
            final int normTopUserId = topUserId < 0 ? 0 : topUserId;

            boolean changed = false;
            for (ConcurrentHashMap.Entry<Integer, Set<String>> entry : lockedAppsByUser.entrySet()) {
                Integer uidObj = entry.getKey();
                Set<String> pkgs = entry.getValue();
                if (uidObj == null || pkgs == null) {
                    continue;
                }
                int uid = uidObj;
                for (String pkg : pkgs) {
                    if (pkg == null) {
                        continue;
                    }
                    String key = cacheKey(uid, pkg);
                    if (uid == normTopUserId && pkg.equals(topPkg)) {
                        cancelPendingRelock(uid, pkg);
                        continue;
                    }
                    boolean unlocked = queryIsUnlocked(uid, pkg);
                    if (!unlocked) {
                        cancelPendingRelock(uid, pkg);
                        unlockStateCache.put(key, Boolean.FALSE);
                        continue;
                    }
                    if (delayMs == 0L) {
                        cancelPendingRelock(uid, pkg);
                        callLockAppLockByApp(uid, pkg);
                        unlockStateCache.put(key, Boolean.FALSE);
                        changed = true;
                    } else {
                        ensurePendingRelockTimer(uid, pkg, delayMs);
                    }
                }
            }
            if (changed) {
                notifyChangedOnMain();
            }
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + ": relock check failed: " + t.getMessage());
        }
    }

    private void ensurePendingRelockTimer(int userId, String pkg, long delayMs) {
        String key = cacheKey(userId, pkg);
        if (pendingRelockRunnables.containsKey(key)) {
            return; // Keep the original countdown running
        }
        Runnable task = () -> {
            pendingRelockRunnables.remove(key);
            relockExecutor.execute(() -> {
                if (!masterEnabled || !isLockedPackage(pkg, userId)) {
                    return;
                }
                String currentTop = queryCurrentTopPackage();
                if (pkg.equals(currentTop)) {
                    return;
                }
                callLockAppLockByApp(userId, pkg);
                unlockStateCache.put(key, Boolean.FALSE);
                notifyChangedOnMain();
            });
        };
        pendingRelockRunnables.put(key, task);
        mainHandler.postDelayed(task, delayMs);
    }

    @SuppressWarnings("deprecation")
    private String queryCurrentTopPackage() {
        Context ctx = appContext;
        if (ctx == null) {
            return null;
        }
        try {
            ActivityManager am = ctx.getSystemService(ActivityManager.class);
            if (am == null) {
                return null;
            }
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks != null && !tasks.isEmpty()) {
                ActivityManager.RunningTaskInfo top = tasks.get(0);
                if (top.topActivity != null) {
                    return top.topActivity.getPackageName();
                }
                if (top.baseActivity != null) {
                    return top.baseActivity.getPackageName();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void cancelPendingRelock(int userId, String pkg) {
        Runnable r = pendingRelockRunnables.remove(cacheKey(userId, pkg));
        if (r != null) {
            mainHandler.removeCallbacks(r);
        }
    }

    private void cancelAllPendingRelocks() {
        for (Runnable r : pendingRelockRunnables.values()) {
            mainHandler.removeCallbacks(r);
        }
        pendingRelockRunnables.clear();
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

    private void scheduleConfigAndRefresh() {
        bgExecutor.execute(() -> {
            Context ctx = appContext;
            if (ctx != null) {
                config = AppLockConfig.loadRemote(ctx);
                updateMasterEnabled(ctx);
            }
            if (config.getRelockDelayMs() < 0L) {
                cancelAllPendingRelocks();
            }
            if (!callbackRegistered) {
                registerBinderCallback();
            }
            refreshAllUsersLockedApps();
            refreshKnownUnlockStates();
            notifyChangedOnMain();
        });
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

    boolean isLockedPackage(String packageName, int userId) {
        if (!masterEnabled || packageName == null || packageName.isEmpty()) {
            return false;
        }
        int normalized = userId < 0 ? 0 : userId;
        Set<String> locked = lockedAppsByUser.get(normalized);
        if (locked == null) {
            locked = queryLockedApps(normalized);
            lockedAppsByUser.put(normalized, locked);
        }
        return locked.contains(packageName);
    }

    boolean shouldRedact(StatusBarNotification sbn) {
        if (!masterEnabled || !config.hideNotifications || sbn == null) {
            return false;
        }
        return shouldRedactPackage(sbn.getPackageName(), extractUserId(sbn));
    }

    boolean shouldRedactPackage(String packageName, int userId) {
        if (!masterEnabled || !config.hideNotifications || packageName == null || packageName.isEmpty()) {
            return false;
        }
        if ("com.android.systemui".equals(packageName)
                || "android".equals(packageName)
                || "com.motorola.motosecurecore".equals(packageName)) {
            return false;
        }
        int normalizedUserId = userId < 0 ? 0 : userId;
        if (!isLockedPackage(packageName, normalizedUserId)) {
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

    private void callLockAppLockByApp(int userId, String packageName) {
        IBinder am = getActivityBinder();
        if (am == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AM_DESCRIPTOR);
            data.writeInt(userId);
            data.writeString(packageName);
            am.transact(TX_LOCK_APP_LOCK_BY_APP, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + ": lockAppLockByApp failed: " + t.getMessage());
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void callModifyLockedApps(int txCode, String pkg, int userId) {
        IBinder am = getActivityBinder();
        if (am == null) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AM_DESCRIPTOR);
            data.writeStringList(Collections.singletonList(pkg));
            data.writeInt(userId);
            am.transact(txCode, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + ": modifyLockedApps(" + txCode + ") failed: " + t.getMessage());
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static String cacheKey(int userId, String pkg) {
        return userId + ":" + pkg;
    }
}
