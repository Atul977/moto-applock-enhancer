package com.atul977.motoapplockenhancer;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Allows launchable system apps to appear inside Motorola's native App Lock list
 * when "Show system apps" is enabled in Moto AppLock Enhancer settings.
 */
final class AppLockListHook {
    private static final String MODEL_CLASS =
            "com.motorola.motosecurecore.model.AppLockerModelImpl";

    private static volatile boolean showSystemApps = true;
    private static volatile boolean observerInstalled;

    private AppLockListHook() {}

    static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        Class<?> cls = XposedHelpers.findClassIfExists(MODEL_CLASS, lpparam.classLoader);
        if (cls == null) {
            XposedBridge.log(MainHook.TAG + ": " + MODEL_CLASS + " not found");
            return;
        }

        hookApplicationInit(lpparam.classLoader);

        XposedHelpers.findAndHookMethod(
                cls,
                "isManage",
                ApplicationInfo.class,
                new XC_MethodHook() {
                    private final ThreadLocal<Integer> savedFlags = new ThreadLocal<>();

                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        savedFlags.remove();
                        if (!showSystemApps) {
                            return;
                        }
                        if (param.args == null || param.args.length == 0
                                || !(param.args[0] instanceof ApplicationInfo)) {
                            return;
                        }
                        ApplicationInfo ai = (ApplicationInfo) param.args[0];
                        if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
                            savedFlags.set(ai.flags);
                            ai.flags &= ~ApplicationInfo.FLAG_SYSTEM;
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Integer orig = savedFlags.get();
                        if (orig == null) {
                            return;
                        }
                        savedFlags.remove();
                        if (param.args != null && param.args.length > 0
                                && param.args[0] instanceof ApplicationInfo) {
                            ((ApplicationInfo) param.args[0]).flags = orig;
                        }
                    }
                });

        XposedBridge.log(MainHook.TAG + ": MotoSecureCore AppLockListHook installed");
    }

    private static void hookApplicationInit(ClassLoader cl) {
        XposedHelpers.findAndHookMethod(
                Application.class,
                "onCreate",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (observerInstalled) {
                            return;
                        }
                        if (!(param.thisObject instanceof Context)) {
                            return;
                        }
                        Context ctx = (Context) param.thisObject;
                        observerInstalled = true;
                        refreshConfig(ctx);
                        try {
                            ctx.getContentResolver().registerContentObserver(
                                    AppLockConfig.CONFIG_URI,
                                    false,
                                    new ContentObserver(new Handler(Looper.getMainLooper())) {
                                        @Override
                                        public void onChange(boolean selfChange) {
                                            refreshConfig(ctx);
                                        }
                                    });
                        } catch (Throwable ignored) {
                        }
                        try {
                            IntentFilter filter = new IntentFilter(AppLockConfig.ACTION_CONFIG_CHANGED);
                            ctx.registerReceiver(new BroadcastReceiver() {
                                @Override
                                public void onReceive(Context c, Intent intent) {
                                    refreshConfig(c);
                                }
                            }, filter, Context.RECEIVER_EXPORTED);
                        } catch (Throwable ignored) {
                        }
                    }
                });
    }

    private static void refreshConfig(Context ctx) {
        try {
            AppLockConfig cfg = AppLockConfig.loadRemote(ctx);
            showSystemApps = cfg.showSystemApps;
        } catch (Throwable ignored) {
        }
    }
}
