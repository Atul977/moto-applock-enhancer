package com.atul977.motoapplockenhancer;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.view.View;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Hides or blurs recent-task preview thumbnails in Motorola Launcher3 for Moto App Lock
 * protected apps while they remain locked. Zero system_server hooks required.
 */
final class Launcher3RecentsHook {
    private static final String AM_DESCRIPTOR = "android.app.IActivityManager";
    private static final int TX_GET_LOCKED_APPS = 291;
    private static final int TX_IS_UNLOCK_APP_LOCK = 297;

    private static final String TASK_THUMBNAIL_CLASS =
            "com.android.quickstep.views.TaskThumbnailView";
    private static final float BLUR_RADIUS_PX = 36f;
    private static final long REFRESH_THROTTLE_MS = 350L;

    private static final ExecutorService BG = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MotoAppLockRecents");
        t.setDaemon(true);
        return t;
    });

    private static final ConcurrentHashMap<Integer, Set<String>> LOCKED_BY_USER = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> UNLOCK_CACHE = new ConcurrentHashMap<>();
    private static final Map<Object, Boolean> ORIG_TASK_APP_LOCKED =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Set<View> BLURRED_VIEWS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static volatile AppLockConfig currentConfig = AppLockConfig.defaults();
    private static volatile boolean initialized;
    private static volatile long lastRefreshElapsed;
    private static volatile IBinder activityBinder;
    private static volatile Method getServiceMethod;

    static {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            getServiceMethod = sm.getMethod("getService", String.class);
        } catch (Throwable ignored) {
        }
    }

    private Launcher3RecentsHook() {}

    static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        Class<?> cls = XposedHelpers.findClassIfExists(TASK_THUMBNAIL_CLASS, lpparam.classLoader);
        if (cls == null) {
            XposedBridge.log(MainHook.TAG + ": " + TASK_THUMBNAIL_CLASS + " not found");
            return;
        }

        XposedBridge.hookAllMethods(cls, "bind", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.thisObject instanceof View) {
                    View view = (View) param.thisObject;
                    ensureInitialized(view.getContext());
                    scheduleThrottledRefresh(view.getContext());
                    applyToThumbnailView(view);
                }
            }
        });

        XposedBridge.hookAllMethods(cls, "setThumbnail", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.thisObject instanceof View) {
                    View view = (View) param.thisObject;
                    ensureInitialized(view.getContext());
                    applyToThumbnailView(view);
                }
            }
        });

        XposedHelpers.findAndHookMethod(
                cls,
                "drawOnCanvas",
                Canvas.class,
                float.class,
                float.class,
                float.class,
                float.class,
                float.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.thisObject instanceof View) {
                            View view = (View) param.thisObject;
                            ensureInitialized(view.getContext());
                            scheduleThrottledRefresh(view.getContext());
                            applyToThumbnailView(view);
                        }
                    }
                });

        XposedHelpers.findAndHookMethod(
                cls,
                "onDraw",
                Canvas.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.thisObject instanceof View) {
                            View view = (View) param.thisObject;
                            ensureInitialized(view.getContext());
                            applyToThumbnailView(view);
                        }
                    }
                });

        XposedBridge.log(MainHook.TAG + ": Launcher3 Recents privacy hook installed");
    }

    private static void ensureInitialized(Context ctx) {
        if (initialized || ctx == null) {
            return;
        }
        Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        synchronized (Launcher3RecentsHook.class) {
            if (initialized) {
                return;
            }
            initialized = true;
        }

        try {
            appCtx.getContentResolver().registerContentObserver(
                    AppLockConfig.CONFIG_URI,
                    false,
                    new ContentObserver(new Handler(Looper.getMainLooper())) {
                        @Override
                        public void onChange(boolean selfChange) {
                            refreshConfigAndStates(appCtx);
                        }
                    });
        } catch (Throwable ignored) {
        }

        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(AppLockConfig.ACTION_CONFIG_CHANGED);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            appCtx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent != null && Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                        UNLOCK_CACHE.clear();
                    }
                    refreshConfigAndStates(c);
                }
            }, filter, Context.RECEIVER_EXPORTED);
        } catch (Throwable ignored) {
        }

        refreshConfigAndStates(appCtx);
    }

    private static void scheduleThrottledRefresh(Context ctx) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastRefreshElapsed < REFRESH_THROTTLE_MS) {
            return;
        }
        lastRefreshElapsed = now;
        BG.execute(() -> {
            refreshLockedAndUnlockStates(0);
        });
    }

    private static void refreshConfigAndStates(Context ctx) {
        lastRefreshElapsed = SystemClock.elapsedRealtime();
        BG.execute(() -> {
            try {
                currentConfig = AppLockConfig.loadRemote(ctx);
            } catch (Throwable ignored) {
            }
            refreshLockedAndUnlockStates(0);
        });
    }

    private static void refreshLockedAndUnlockStates(int userId) {
        Set<String> locked = queryLockedApps(userId);
        LOCKED_BY_USER.put(userId, locked);
        Set<String> validKeys = new HashSet<>();
        for (String pkg : locked) {
            String key = userId + ":" + pkg;
            validKeys.add(key);
            UNLOCK_CACHE.put(key, queryIsUnlocked(userId, pkg));
        }
        UNLOCK_CACHE.keySet().retainAll(validKeys);
    }

    private static void applyToThumbnailView(View view) {
        try {
            Object task = XposedHelpers.getObjectField(view, "mTask");
            if (task == null) {
                clearBlur(view);
                return;
            }
            String pkg = extractTaskPackage(task);
            int userId = extractTaskUserId(task);
            boolean shouldProtect = pkg != null && isAppCurrentlyLocked(pkg, userId);
            int mode = currentConfig.recentsMode;

            if (!shouldProtect || mode == AppLockConfig.RECENTS_OFF) {
                restoreTaskFlag(task);
                clearBlur(view);
                return;
            }

            if (!ORIG_TASK_APP_LOCKED.containsKey(task)) {
                try {
                    ORIG_TASK_APP_LOCKED.put(task, XposedHelpers.getBooleanField(task, "isAppLocked"));
                } catch (Throwable ignored) {
                }
            }

            if (mode == AppLockConfig.RECENTS_HIDE) {
                clearBlur(view);
                XposedHelpers.setBooleanField(task, "isAppLocked", true);
            } else if (mode == AppLockConfig.RECENTS_BLUR) {
                // Keep snapshot visible behind the hardware blur effect.
                XposedHelpers.setBooleanField(task, "isAppLocked", false);
                if (BLURRED_VIEWS.add(view)) {
                    view.setRenderEffect(
                            RenderEffect.createBlurEffect(
                                    BLUR_RADIUS_PX, BLUR_RADIUS_PX, Shader.TileMode.CLAMP));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void restoreTaskFlag(Object task) {
        Boolean orig = ORIG_TASK_APP_LOCKED.remove(task);
        if (orig != null) {
            try {
                XposedHelpers.setBooleanField(task, "isAppLocked", orig);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void clearBlur(View view) {
        if (BLURRED_VIEWS.remove(view)) {
            try {
                view.setRenderEffect(null);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isAppCurrentlyLocked(String pkg, int userId) {
        int normalized = userId < 0 ? 0 : userId;
        Set<String> locked = LOCKED_BY_USER.get(normalized);
        if (locked == null || !locked.contains(pkg)) {
            return false;
        }
        Boolean unlocked = UNLOCK_CACHE.get(normalized + ":" + pkg);
        return !Boolean.TRUE.equals(unlocked);
    }

    private static String extractTaskPackage(Object task) {
        try {
            Object key = XposedHelpers.getObjectField(task, "key");
            if (key == null) {
                return null;
            }
            Object baseActivity = XposedHelpers.getObjectField(key, "baseActivity");
            if (baseActivity instanceof ComponentName) {
                return ((ComponentName) baseActivity).getPackageName();
            }
            Object baseIntent = XposedHelpers.getObjectField(key, "baseIntent");
            if (baseIntent instanceof Intent) {
                Intent intent = (Intent) baseIntent;
                if (intent.getComponent() != null) {
                    return intent.getComponent().getPackageName();
                }
                return intent.getPackage();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int extractTaskUserId(Object task) {
        try {
            Object key = XposedHelpers.getObjectField(task, "key");
            if (key != null) {
                return XposedHelpers.getIntField(key, "userId");
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static IBinder getActivityBinder() {
        IBinder current = activityBinder;
        if (current != null && current.pingBinder()) {
            return current;
        }
        Method m = getServiceMethod;
        if (m == null) {
            return null;
        }
        try {
            current = (IBinder) m.invoke(null, "activity");
            activityBinder = current;
            return current;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Set<String> queryLockedApps(int userId) {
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

    private static boolean queryIsUnlocked(int userId, String pkg) {
        IBinder am = getActivityBinder();
        if (am == null) {
            return true;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AM_DESCRIPTOR);
            data.writeInt(userId);
            data.writeString(pkg);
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
}
