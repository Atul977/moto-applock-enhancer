package com.atul977.motoapplockenhancer;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Xposed entry point for Moto AppLock Enhancer.
 * Scoped strictly to com.motorola.motosecurecore and com.android.systemui
 * so no system_server hook or reboot is required.
 */
public final class MainHook implements IXposedHookLoadPackage {
    static final String TAG = "MotoAppLockEnhancer";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.packageName == null) {
            return;
        }
        try {
            if ("com.motorola.motosecurecore".equals(lpparam.packageName)) {
                AppLockListHook.init(lpparam);
            } else if ("com.android.systemui".equals(lpparam.packageName)) {
                AppLockNotificationHook.init(lpparam);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": error initializing hooks for " + lpparam.packageName);
            XposedBridge.log(t);
        }
    }
}
