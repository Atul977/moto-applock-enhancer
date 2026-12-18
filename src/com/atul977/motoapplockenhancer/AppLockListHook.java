package com.atul977.motoapplockenhancer;

import android.content.pm.ApplicationInfo;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Removes Moto Secure Core's FLAG_SYSTEM exclusion in AppLockerModelImpl.isManage(ApplicationInfo)
 * so launchable system apps (Google Photos, Chrome, Play Store, Files, etc.) can be toggled
 * in Settings > Security & privacy > Moto Secure > App Lock.
 */
public final class AppLockListHook {
    private static final String MODEL_CLASS = "com.motorola.motosecurecore.model.AppLockerModelImpl";
    private static final ThreadLocal<Integer> SAVED_FLAGS = new ThreadLocal<>();

    private AppLockListHook() {}

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        Class<?> modelClass = XposedHelpers.findClassIfExists(MODEL_CLASS, lpparam.classLoader);
        if (modelClass == null) {
            XposedBridge.log(MainHook.TAG + ": " + MODEL_CLASS + " not found");
            return;
        }

        XposedHelpers.findAndHookMethod(
                modelClass,
                "isManage",
                ApplicationInfo.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Object arg0 = param.args != null && param.args.length > 0 ? param.args[0] : null;
                        if (!(arg0 instanceof ApplicationInfo)) {
                            return;
                        }
                        ApplicationInfo info = (ApplicationInfo) arg0;
                        if ((info.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
                            SAVED_FLAGS.set(info.flags);
                            // Temporarily mask FLAG_SYSTEM while preserving UID == 1000,
                            // launcher-only, IME, and self-package safety checks.
                            info.flags &= ~ApplicationInfo.FLAG_SYSTEM;
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Integer origFlags = SAVED_FLAGS.get();
                        if (origFlags == null) {
                            return;
                        }
                        SAVED_FLAGS.remove();
                        Object arg0 = param.args != null && param.args.length > 0 ? param.args[0] : null;
                        if (arg0 instanceof ApplicationInfo) {
                            ((ApplicationInfo) arg0).flags = origFlags;
                        }
                    }
                });

        XposedBridge.log(MainHook.TAG + ": hooked AppLockerModelImpl.isManage");
    }
}
