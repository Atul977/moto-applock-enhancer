package com.atul977.motoapplockenhancer;

import android.app.KeyguardManager;
import android.app.Notification;
import android.content.Context;
import android.service.notification.StatusBarNotification;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Redacts notification contents (sender name, message text, messenger profile photo,
 * and custom app publicVersion layouts) for Moto App Lock protected apps while they remain locked,
 * and updates live notifications immediately when unlocked or re-locked.
 */
public final class AppLockNotificationHook {
    private static final int REDACTION_TYPE_NONE = 0;
    private static final int REDACTION_TYPE_PUBLIC = 1;

    private static final String NLUM_CLASS =
            "com.android.systemui.statusbar.NotificationLockscreenUserManagerImpl";
    private static final String SCC_CLASS =
            "com.android.systemui.statusbar.notification.collection.coordinator.SensitiveContentCoordinatorImpl";
    private static final String ROW_CLASS =
            "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow";
    private static final String BINDER_COMPANION_CLASS =
            "com.android.systemui.statusbar.notification.row.NotificationRowContentBinderImpl$Companion";
    private static final String NOTIF_ENTRY_CLASS =
            "com.android.systemui.statusbar.notification.collection.NotificationEntry";

    private static volatile WeakReference<Object> lockscreenUserManagerRef = new WeakReference<>(null);
    private static volatile WeakReference<Object> sensitiveCoordinatorRef = new WeakReference<>(null);
    private static volatile WeakReference<Context> sysUiContextRef = new WeakReference<>(null);
    private static volatile Method stateFlowUpdateMethod;

    private static final Set<Object> TRACKED_ROWS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Map<Object, Boolean> FORCED_ROWS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final ThreadLocal<Integer> STRIP_PUBLIC_DEPTH =
            ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Notification> SAVED_PUBLIC_VERSION = new ThreadLocal<>();

    private static final AppLockStateTracker TRACKER =
            new AppLockStateTracker(AppLockNotificationHook::refreshAllNotifications);

    private AppLockNotificationHook() {}

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        ClassLoader cl = lpparam.classLoader;
        hookLockscreenUserManager(cl);
        hookSensitiveContentCoordinator(cl);
        hookExpandableNotificationRow(cl);
        hookContentInflation(cl);
        hookMakePublicContentView();
        XposedBridge.log(MainHook.TAG + ": SystemUI notification redaction hooks installed");
    }

    private static void hookLockscreenUserManager(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(NLUM_CLASS, cl);
        if (cls == null) {
            XposedBridge.log(MainHook.TAG + ": " + NLUM_CLASS + " not found");
            return;
        }

        XposedBridge.hookAllConstructors(cls, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                lockscreenUserManagerRef = new WeakReference<>(param.thisObject);
                try {
                    Object ctxObj = XposedHelpers.getObjectField(param.thisObject, "mContext");
                    if (ctxObj instanceof Context) {
                        captureContext((Context) ctxObj);
                    }
                } catch (Throwable ignored) {
                }
            }
        });

        XposedBridge.hookAllMethods(cls, "getRedactionType", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                lockscreenUserManagerRef = new WeakReference<>(param.thisObject);
                if (sysUiContextRef.get() == null) {
                    try {
                        Object ctxObj = XposedHelpers.getObjectField(param.thisObject, "mContext");
                        if (ctxObj instanceof Context) {
                            captureContext((Context) ctxObj);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object res = param.getResult();
                if (!(res instanceof Integer) || (Integer) res != REDACTION_TYPE_NONE) {
                    return;
                }
                Object entry = param.args != null && param.args.length > 0 ? param.args[0] : null;
                if (shouldRedactEntry(entry)) {
                    param.setResult(REDACTION_TYPE_PUBLIC);
                }
            }
        });
    }

    private static void hookSensitiveContentCoordinator(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(SCC_CLASS, cl);
        if (cls == null) {
            XposedBridge.log(MainHook.TAG + ": " + SCC_CLASS + " not found");
            return;
        }

        XposedBridge.hookAllMethods(cls, "attach", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sensitiveCoordinatorRef = new WeakReference<>(param.thisObject);
            }
        });

        XposedBridge.hookAllMethods(cls, "onBeforeRenderList$1", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sensitiveCoordinatorRef = new WeakReference<>(param.thisObject);
                Object listArg = param.args != null && param.args.length > 0 ? param.args[0] : null;
                if (!(listArg instanceof List<?>)) {
                    return;
                }
                applySensitiveStateForList((List<?>) listArg);
            }
        });
    }

    private static void hookExpandableNotificationRow(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(ROW_CLASS, cl);
        if (cls == null) {
            XposedBridge.log(MainHook.TAG + ": " + ROW_CLASS + " not found");
            return;
        }

        XposedHelpers.findAndHookMethod(
                cls,
                "setSensitive",
                boolean.class,
                boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        trackRow(param.thisObject);
                        if (isRowLocked(param.thisObject)) {
                            param.args[0] = Boolean.TRUE;
                            param.args[1] = Boolean.TRUE;
                            FORCED_ROWS.put(param.thisObject, Boolean.TRUE);
                        }
                    }
                });

        XposedHelpers.findAndHookMethod(
                cls,
                "setHideSensitive",
                boolean.class,
                boolean.class,
                long.class,
                long.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        trackRow(param.thisObject);
                        if (isRowLocked(param.thisObject)) {
                            param.args[0] = Boolean.TRUE;
                            FORCED_ROWS.put(param.thisObject, Boolean.TRUE);
                        }
                    }
                });

        XposedHelpers.findAndHookMethod(
                cls,
                "setHideSensitiveForIntrinsicHeight",
                boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        trackRow(param.thisObject);
                        if (isRowLocked(param.thisObject)) {
                            param.args[0] = Boolean.TRUE;
                            FORCED_ROWS.put(param.thisObject, Boolean.TRUE);
                        }
                    }
                });

        XposedHelpers.findAndHookMethod(
                cls,
                "shouldShowPublic",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!Boolean.TRUE.equals(param.getResult()) && isRowLocked(param.thisObject)) {
                            param.setResult(Boolean.TRUE);
                        }
                    }
                });
    }

    private static void hookContentInflation(ClassLoader cl) {
        Class<?> companionCls = XposedHelpers.findClassIfExists(BINDER_COMPANION_CLASS, cl);
        if (companionCls == null) {
            XposedBridge.log(MainHook.TAG + ": " + BINDER_COMPANION_CLASS + " not found");
            return;
        }

        XposedBridge.hookAllMethods(companionCls, "access$beginInflationAsync", new XC_MethodHook() {
            private final ThreadLocal<Boolean> activeCall = ThreadLocal.withInitial(() -> false);

            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Object entry = findNotificationEntry(param.args);
                if (entry != null && shouldRedactEntry(entry)) {
                    STRIP_PUBLIC_DEPTH.set(STRIP_PUBLIC_DEPTH.get() + 1);
                    activeCall.set(Boolean.TRUE);
                } else {
                    activeCall.set(Boolean.FALSE);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(activeCall.get())) {
                    activeCall.set(Boolean.FALSE);
                    int next = STRIP_PUBLIC_DEPTH.get() - 1;
                    STRIP_PUBLIC_DEPTH.set(Math.max(0, next));
                }
            }
        });
    }

    private static void hookMakePublicContentView() {
        XposedHelpers.findAndHookMethod(
                Notification.Builder.class,
                "makePublicContentView",
                boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        boolean strip = STRIP_PUBLIC_DEPTH.get() > 0;
                        if (!strip) {
                            try {
                                Object ctxObj = XposedHelpers.getObjectField(param.thisObject, "mContext");
                                if (ctxObj instanceof Context) {
                                    Context builderCtx = (Context) ctxObj;
                                    strip = TRACKER.shouldRedactPackage(
                                            builderCtx.getPackageName(),
                                            AppLockStateTracker.extractContextUserId(builderCtx));
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        if (!strip) {
                            return;
                        }
                        Notification n = (Notification) XposedHelpers.getObjectField(param.thisObject, "mN");
                        if (n != null && n.publicVersion != null) {
                            SAVED_PUBLIC_VERSION.set(n.publicVersion);
                            // Strip app-supplied publicVersion so Android's generic
                            // "Contents hidden" header without sender/avatar is generated instead.
                            n.publicVersion = null;
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Notification saved = SAVED_PUBLIC_VERSION.get();
                        if (saved == null) {
                            return;
                        }
                        SAVED_PUBLIC_VERSION.remove();
                        Notification n = (Notification) XposedHelpers.getObjectField(param.thisObject, "mN");
                        if (n != null) {
                            n.publicVersion = saved;
                        }
                    }
                });
    }

    private static void captureContext(Context ctx) {
        if (ctx != null) {
            sysUiContextRef = new WeakReference<>(ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx);
            TRACKER.ensureInitialized(ctx);
        }
    }

    private static void trackRow(Object row) {
        if (row != null) {
            TRACKED_ROWS.add(row);
            if (sysUiContextRef.get() == null && row instanceof View) {
                captureContext(((View) row).getContext());
            }
        }
    }

    private static boolean isRowLocked(Object row) {
        StatusBarNotification sbn = getRowSbn(row);
        return sbn != null && TRACKER.shouldRedact(sbn);
    }

    private static StatusBarNotification getRowSbn(Object row) {
        if (row == null) {
            return null;
        }
        try {
            Object adapter = XposedHelpers.getObjectField(row, "mEntryAdapter");
            if (adapter != null) {
                Object sbn = XposedHelpers.callMethod(adapter, "getSbn");
                if (sbn instanceof StatusBarNotification) {
                    return (StatusBarNotification) sbn;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean shouldRedactEntry(Object entry) {
        if (entry == null) {
            return false;
        }
        try {
            Object sbn = XposedHelpers.getObjectField(entry, "mSbn");
            if (sbn instanceof StatusBarNotification) {
                return TRACKER.shouldRedact((StatusBarNotification) sbn);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static Object findNotificationEntry(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (arg != null && NOTIF_ENTRY_CLASS.equals(arg.getClass().getName())) {
                return arg;
            }
        }
        return null;
    }

    private static void applySensitiveStateForList(List<?> entries) {
        for (Object item : entries) {
            processPipelineEntry(item);
        }
    }

    private static void processPipelineEntry(Object item) {
        if (item == null) {
            return;
        }
        if (NOTIF_ENTRY_CLASS.equals(item.getClass().getName())) {
            applySensitiveToNotificationEntry(item);
            return;
        }
        try {
            Object rep = XposedHelpers.callMethod(item, "getRepresentativeEntry");
            if (rep != null) {
                applySensitiveToNotificationEntry(rep);
            }
        } catch (Throwable ignored) {
        }
        try {
            Object children = XposedHelpers.getObjectField(item, "mUnmodifiableChildren");
            if (children instanceof List<?>) {
                for (Object child : (List<?>) children) {
                    processPipelineEntry(child);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void applySensitiveToNotificationEntry(Object entry) {
        if (!shouldRedactEntry(entry)) {
            return;
        }
        try {
            Object row = XposedHelpers.getObjectField(entry, "row");
            if (row != null) {
                trackRow(row);
                XposedHelpers.callMethod(row, "setSensitive", true, true);
                FORCED_ROWS.put(row, Boolean.TRUE);
            }

            Object stateFlow = XposedHelpers.getObjectField(entry, "mSensitive");
            if (stateFlow != null && !Boolean.TRUE.equals(XposedHelpers.callMethod(stateFlow, "getValue"))) {
                updateStateFlowTrue(stateFlow);
                Object listenerSet = XposedHelpers.getObjectField(entry, "mOnSensitivityChangedListeners");
                if (listenerSet != null) {
                    Object listeners = XposedHelpers.getObjectField(listenerSet, "listeners");
                    if (listeners instanceof Iterable<?>) {
                        for (Object listener : (Iterable<?>) listeners) {
                            if (listener != null) {
                                XposedHelpers.callMethod(listener, "onSensitivityChanged", entry);
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private static void updateStateFlowTrue(Object stateFlow) {
        try {
            Method m = stateFlowUpdateMethod;
            if (m == null) {
                m = stateFlow.getClass().getMethod("updateState", Object.class, Object.class);
                stateFlowUpdateMethod = m;
            }
            m.invoke(stateFlow, null, Boolean.TRUE);
        } catch (Throwable t) {
            try {
                XposedHelpers.callMethod(stateFlow, "setValue", Boolean.TRUE);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void refreshAllNotifications() {
        List<Object> rows;
        synchronized (TRACKED_ROWS) {
            rows = new ArrayList<>(TRACKED_ROWS);
        }
        boolean keyguardLocked = isKeyguardLocked();
        for (Object row : rows) {
            if (row == null) {
                continue;
            }
            try {
                boolean locked = isRowLocked(row);
                if (locked) {
                    FORCED_ROWS.put(row, Boolean.TRUE);
                    XposedHelpers.callMethod(row, "setSensitive", true, true);
                    XposedHelpers.callMethod(row, "setHideSensitive", true, false, 0L, 0L);
                    XposedHelpers.callMethod(row, "setHideSensitiveForIntrinsicHeight", true);
                } else if (Boolean.TRUE.equals(FORCED_ROWS.remove(row)) && !keyguardLocked) {
                    XposedHelpers.callMethod(row, "setSensitive", false, false);
                    XposedHelpers.callMethod(row, "setHideSensitive", false, false, 0L, 0L);
                    XposedHelpers.callMethod(row, "setHideSensitiveForIntrinsicHeight", false);
                }
            } catch (Throwable ignored) {
            }
        }

        Object nlum = lockscreenUserManagerRef.get();
        if (nlum != null) {
            try {
                XposedHelpers.callMethod(nlum, "notifyNotificationStateChanged");
            } catch (Throwable ignored) {
            }
        }

        Object scc = sensitiveCoordinatorRef.get();
        if (scc != null) {
            try {
                XposedHelpers.callMethod(scc, "invalidateList", "MotoAppLockChanged");
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isKeyguardLocked() {
        Context ctx = sysUiContextRef.get();
        if (ctx == null) {
            return false;
        }
        try {
            KeyguardManager km = ctx.getSystemService(KeyguardManager.class);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable t) {
            return false;
        }
    }
}
