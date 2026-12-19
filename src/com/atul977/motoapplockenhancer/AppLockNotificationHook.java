package com.atul977.motoapplockenhancer;

import android.app.KeyguardManager;
import android.app.Notification;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Redacts notification contents for Moto App Lock protected apps while they remain locked,
 * renders a self-contained HyperOS/ColorOS-style card ("Sensitive content" / "Tap to open" by
 * default) with proper vertical height and centered alignment, keeps notifications dismissible
 * when unlocked, and updates live notifications immediately on lock/unlock/settings changes.
 */
public final class AppLockNotificationHook {
    private static final int REDACTION_TYPE_NONE = 0;
    private static final int REDACTION_TYPE_PUBLIC = 1;

    private static final String CARD_OVERLAY_TAG = "moto_applock_sensitive_card";

    private static final String EXTRA_APP_INFO = "android.appInfo";
    private static final String EXTRA_SUBST_NAME = "android.substName";
    private static final String EXTRA_SHOW_WHEN = "android.showWhen";
    private static final String EXTRA_SHOW_CHRONOMETER = "android.showChronometer";
    private static final String EXTRA_CHRONOMETER_COUNT_DOWN = "android.chronometerCountDown";

    private static final Notification NO_PUBLIC_VERSION = new Notification();

    private static final String NLUM_CLASS =
            "com.android.systemui.statusbar.NotificationLockscreenUserManagerImpl";
    private static final String SCC_CLASS =
            "com.android.systemui.statusbar.notification.collection.coordinator.SensitiveContentCoordinatorImpl";
    private static final String ROW_CLASS =
            "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow";
    private static final String NCV_CLASS =
            "com.android.systemui.statusbar.notification.row.NotificationContentView";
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
    private static final Map<View, Integer> ORIG_ROOT_HEIGHT =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<View, Integer> ORIG_CHILD_VISIBILITY =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final ThreadLocal<Integer> STRIP_PUBLIC_DEPTH =
            ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Deque<Notification>> SAVED_PUBLIC_VERSIONS =
            ThreadLocal.withInitial(ArrayDeque::new);

    private static final AppLockStateTracker TRACKER =
            new AppLockStateTracker(AppLockNotificationHook::refreshAllNotifications);

    private AppLockNotificationHook() {}

    public static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        ClassLoader cl = lpparam.classLoader;
        TRACKER.installTaskListenerHook(cl);
        hookLockscreenUserManager(cl);
        hookSensitiveContentCoordinator(cl);
        hookExpandableNotificationRow(cl);
        hookNotificationContentView(cl);
        hookContentInflation(cl);
        hookMakePublicContentView();
        XposedBridge.log(MainHook.TAG + ": SystemUI notification + relock hooks installed");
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
                            // Keep param.args[1] (mSensitiveHiddenInGeneral) untouched so
                            // ExpandableNotificationRow.canViewBeDismissed() stays true when unlocked.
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

        // Crucial: ExpandableNotificationRow.getIntrinsicHeightDefault() delegates to
        // getMinHeight(false) when (mSensitive && mHideSensitiveForIntrinsicHeight).
        // Returning our configured card height here ensures the shade card bounds match our overlay.
        XposedHelpers.findAndHookMethod(
                cls,
                "getMinHeight",
                boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!(param.thisObject instanceof View)) {
                            return;
                        }
                        if (!isRowLocked(param.thisObject)) {
                            return;
                        }
                        Object res = param.getResult();
                        if (!(res instanceof Integer)) {
                            return;
                        }
                        int target = targetCardHeightPx((View) param.thisObject, TRACKER.getConfig());
                        if (target > (Integer) res) {
                            param.setResult(target);
                        }
                    }
                });

        XposedHelpers.findAndHookMethod(
                cls,
                "getIntrinsicHeightDefault",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!(param.thisObject instanceof View)) {
                            return;
                        }
                        if (!isRowLocked(param.thisObject)) {
                            return;
                        }
                        Object res = param.getResult();
                        if (!(res instanceof Integer)) {
                            return;
                        }
                        int target = targetCardHeightPx((View) param.thisObject, TRACKER.getConfig());
                        if (target > (Integer) res) {
                            param.setResult(target);
                        }
                    }
                });
    }

    private static void hookNotificationContentView(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(NCV_CLASS, cl);
        if (cls == null) {
            XposedBridge.log(MainHook.TAG + ": " + NCV_CLASS + " not found");
            return;
        }

        XposedHelpers.findAndHookMethod(
                cls,
                "setContractedChild",
                View.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        View child = param.args != null && param.args.length > 0
                                && param.args[0] instanceof View ? (View) param.args[0] : null;
                        if (child == null) {
                            return;
                        }
                        try {
                            Object row = XposedHelpers.getObjectField(
                                    param.thisObject, "mContainingNotification");
                            if (row == null) {
                                return;
                            }
                            Object publicLayout = XposedHelpers.getObjectField(row, "mPublicLayout");
                            if (publicLayout != param.thisObject) {
                                return;
                            }
                            trackRow(row);
                            updateCardOverlay(child, isRowLocked(row), row);
                        } catch (Throwable ignored) {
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
                    private final ThreadLocal<Boolean> replacedStackMarker =
                            ThreadLocal.withInitial(() -> Boolean.FALSE);

                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        replacedStackMarker.set(Boolean.FALSE);
                        Context builderCtx = null;
                        try {
                            Object ctxObj = XposedHelpers.getObjectField(param.thisObject, "mContext");
                            if (ctxObj instanceof Context) {
                                builderCtx = (Context) ctxObj;
                            }
                        } catch (Throwable ignored) {
                        }

                        boolean redact = STRIP_PUBLIC_DEPTH.get() > 0;
                        if (!redact && builderCtx != null) {
                            redact = TRACKER.shouldRedactPackage(
                                    builderCtx.getPackageName(),
                                    AppLockStateTracker.extractContextUserId(builderCtx));
                        }
                        if (!redact) {
                            return;
                        }

                        Notification n = (Notification) XposedHelpers.getObjectField(param.thisObject, "mN");
                        if (n == null) {
                            return;
                        }
                        Notification synthetic = buildSensitivePublicNotification(builderCtx, n);
                        if (synthetic == null) {
                            return;
                        }
                        SAVED_PUBLIC_VERSIONS.get().push(
                                n.publicVersion != null ? n.publicVersion : NO_PUBLIC_VERSION);
                        n.publicVersion = synthetic;
                        replacedStackMarker.set(Boolean.TRUE);
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!Boolean.TRUE.equals(replacedStackMarker.get())) {
                            return;
                        }
                        replacedStackMarker.set(Boolean.FALSE);
                        Deque<Notification> stack = SAVED_PUBLIC_VERSIONS.get();
                        if (stack.isEmpty()) {
                            return;
                        }
                        Notification saved = stack.pop();
                        Notification n = (Notification) XposedHelpers.getObjectField(param.thisObject, "mN");
                        if (n != null) {
                            n.publicVersion = (saved == NO_PUBLIC_VERSION) ? null : saved;
                        }
                    }
                });
    }

    private static Notification buildSensitivePublicNotification(Context builderCtx, Notification orig) {
        try {
            Context ctx = builderCtx != null ? builderCtx : sysUiContextRef.get();
            if (ctx == null) {
                return null;
            }
            AppLockConfig cfg = TRACKER.getConfig();
            String title = cfg.notifTitle;
            String subtitle = cfg.notifSubtitle;

            String channelId = orig.getChannelId();
            if (channelId == null || channelId.isEmpty()) {
                channelId = "moto_applock_sensitive";
            }
            Notification.Builder b = new Notification.Builder(ctx, channelId);
            Icon smallIcon = orig.getSmallIcon();
            if (smallIcon != null) {
                b.setSmallIcon(smallIcon);
            } else if (orig.icon != 0) {
                b.setSmallIcon(orig.icon);
            } else {
                b.setSmallIcon(android.R.drawable.ic_lock_lock);
            }
            b.setColor(orig.color);
            if (orig.when > 0L) {
                b.setWhen(orig.when);
                b.setShowWhen(true);
            } else {
                b.setShowWhen(false);
            }
            b.setContentTitle(title);
            if (subtitle != null && !subtitle.isEmpty()) {
                b.setContentText(subtitle);
            }

            Notification pub = b.build();
            Bundle extras = pub.extras != null ? new Bundle(pub.extras) : new Bundle();
            ApplicationInfo appInfo = null;
            if (orig.extras != null) {
                try {
                    appInfo = orig.extras.getParcelable(EXTRA_APP_INFO, ApplicationInfo.class);
                } catch (Throwable ignored) {
                }
                String substName = orig.extras.getString(EXTRA_SUBST_NAME);
                if (substName != null && !substName.isEmpty()) {
                    extras.putString(EXTRA_SUBST_NAME, substName);
                }
            }
            if (appInfo == null && builderCtx != null) {
                appInfo = builderCtx.getApplicationInfo();
            }
            if (appInfo != null) {
                extras.putParcelable(EXTRA_APP_INFO, appInfo);
            }
            extras.putBoolean(EXTRA_SHOW_WHEN, orig.when > 0L);
            extras.putBoolean(EXTRA_SHOW_CHRONOMETER, false);
            extras.putBoolean(EXTRA_CHRONOMETER_COUNT_DOWN, false);
            extras.putCharSequence(Notification.EXTRA_TITLE, title);
            if (subtitle != null && !subtitle.isEmpty()) {
                extras.putCharSequence(Notification.EXTRA_TEXT, subtitle);
            } else {
                extras.remove(Notification.EXTRA_TEXT);
            }
            pub.extras = extras;
            return pub;
        } catch (Throwable t) {
            XposedBridge.log(MainHook.TAG + ": failed to build sensitive public card: " + t.getMessage());
            return null;
        }
    }

    private static int targetCardHeightPx(View refView, AppLockConfig cfg) {
        float dpHeight;
        switch (cfg.notifHeightMode) {
            case AppLockConfig.NOTIF_SIZE_COMPACT:
                dpHeight = 72f;
                break;
            case AppLockConfig.NOTIF_SIZE_SPACIOUS:
                dpHeight = 96f;
                break;
            case AppLockConfig.NOTIF_SIZE_NORMAL:
            default:
                dpHeight = 84f;
                break;
        }
        return dp(refView, dpHeight);
    }

    private static void updateCardOverlay(View child, boolean locked, Object row) {
        if (!(child instanceof ViewGroup)) {
            return;
        }
        ViewGroup root = (ViewGroup) child;
        View existing = root.findViewWithTag(CARD_OVERLAY_TAG);

        if (!locked) {
            if (existing != null) {
                root.removeView(existing);
            }
            restoreOriginalChildren(root);
            Integer origH = ORIG_ROOT_HEIGHT.remove(root);
            if (origH != null && root.getLayoutParams() != null) {
                root.getLayoutParams().height = origH;
                root.requestLayout();
                notifyRowHeightChanged(row);
            }
            return;
        }

        AppLockConfig cfg = TRACKER.getConfig();
        int targetH = targetCardHeightPx(root, cfg);
        boolean isDark = (root.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;

        int primaryColor = findSampleTextColor(root, true,
                isDark ? Color.parseColor("#F1F3F6") : Color.parseColor("#1A1C1E"));
        int secondaryColor = findSampleTextColor(root, false,
                isDark ? Color.parseColor("#B0B7C3") : Color.parseColor("#5F6368"));

        // Save original root height once and expand container to match getMinHeight/getIntrinsicHeight
        ViewGroup.LayoutParams lp = root.getLayoutParams();
        if (lp != null) {
            if (!ORIG_ROOT_HEIGHT.containsKey(root)) {
                ORIG_ROOT_HEIGHT.put(root, lp.height);
            }
            if (lp.height != targetH) {
                lp.height = targetH;
                root.setLayoutParams(lp);
            }
        }
        root.setMinimumHeight(targetH);

        // Hide original template children cleanly without removing them (keeps wrapper IDs valid)
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if (c == existing || CARD_OVERLAY_TAG.equals(c.getTag())) {
                continue;
            }
            if (!ORIG_CHILD_VISIBILITY.containsKey(c)) {
                ORIG_CHILD_VISIBILITY.put(c, c.getVisibility());
            }
            if (c.getVisibility() != View.INVISIBLE) {
                c.setVisibility(View.INVISIBLE);
            }
        }

        // Resolve crisp app icon & time text
        StatusBarNotification sbn = getRowSbn(row);
        Drawable appIcon = resolveAppIcon(root, sbn);
        String timeStr = formatTime(sbn);

        float titleSp;
        float subSp;
        float timeSp;
        int gapDp;
        int iconDp;
        switch (cfg.notifHeightMode) {
            case AppLockConfig.NOTIF_SIZE_COMPACT:
                titleSp = 14.5f;
                subSp = 12.5f;
                timeSp = 12f;
                gapDp = 3;
                iconDp = 36;
                break;
            case AppLockConfig.NOTIF_SIZE_SPACIOUS:
                titleSp = 16.5f;
                subSp = 14f;
                timeSp = 12.5f;
                gapDp = 6;
                iconDp = 42;
                break;
            case AppLockConfig.NOTIF_SIZE_NORMAL:
            default:
                titleSp = 15.5f;
                subSp = 13.5f;
                timeSp = 12.5f;
                gapDp = 4;
                iconDp = 40;
                break;
        }

        if (existing != null) {
            root.removeView(existing);
        }

        Context ctx = root.getContext();
        LinearLayout card = new LinearLayout(ctx);
        card.setTag(CARD_OVERLAY_TAG);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(root, 16), dp(root, 8), dp(root, 16), dp(root, 8));
        card.setClickable(false);
        card.setFocusable(false);

        ImageView iconView = new ImageView(ctx);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (appIcon != null) {
            iconView.setImageDrawable(appIcon);
        } else {
            iconView.setImageResource(android.R.drawable.ic_lock_lock);
        }
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                dp(root, iconDp), dp(root, iconDp));
        iconLp.rightMargin = dp(root, 14);
        card.addView(iconView, iconLp);

        LinearLayout textCol = new LinearLayout(ctx);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        textCol.addView(topRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView titleTv = new TextView(ctx);
        titleTv.setText(cfg.notifTitle);
        titleTv.setTextColor(primaryColor);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSp);
        titleTv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (!timeStr.isEmpty()) {
            TextView timeTv = new TextView(ctx);
            timeTv.setText("  •  " + timeStr);
            timeTv.setTextColor(secondaryColor);
            timeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, timeSp);
            timeTv.setSingleLine(true);
            topRow.addView(timeTv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        if (cfg.notifSubtitle != null && !cfg.notifSubtitle.isEmpty()) {
            TextView subTv = new TextView(ctx);
            subTv.setText(cfg.notifSubtitle);
            subTv.setTextColor(secondaryColor);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, subSp);
            subTv.setSingleLine(true);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = dp(root, gapDp);
            textCol.addView(subTv, subLp);
        }

        ViewGroup.LayoutParams overlayLp;
        if (root instanceof FrameLayout) {
            FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, targetH);
            flp.gravity = Gravity.CENTER_VERTICAL;
            overlayLp = flp;
        } else {
            overlayLp = new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, targetH);
        }
        root.addView(card, overlayLp);
        root.requestLayout();
        notifyRowHeightChanged(row);
    }

    private static void restoreOriginalChildren(ViewGroup root) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            Integer origVis = ORIG_CHILD_VISIBILITY.remove(c);
            if (origVis != null) {
                c.setVisibility(origVis);
            }
        }
    }

    private static Drawable resolveAppIcon(ViewGroup root, StatusBarNotification sbn) {
        // Prefer the actual app launcher icon so WhatsApp/Telegram keep their crisp full-color badge
        if (sbn != null) {
            try {
                Context sysCtx = sysUiContextRef.get() != null ? sysUiContextRef.get() : root.getContext();
                PackageManager pm = sysCtx.getPackageManager();
                return pm.getApplicationIcon(sbn.getPackageName());
            } catch (Throwable ignored) {
            }
        }
        // Fallback: reuse the notification's own icon ImageView drawable
        try {
            View iv = root.findViewById(android.R.id.icon);
            if (iv instanceof ImageView && ((ImageView) iv).getDrawable() != null) {
                return ((ImageView) iv).getDrawable();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String formatTime(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) {
            return "";
        }
        long when = sbn.getNotification().when;
        if (when <= 0L) {
            when = sbn.getPostTime();
        }
        if (when <= 0L) {
            return "";
        }
        long now = System.currentTimeMillis();
        if (Math.abs(now - when) < 60_000L) {
            return "Now";
        }
        try {
            return DateUtils.getRelativeTimeSpanString(
                    when, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int findSampleTextColor(View view, boolean isTitle, int fallback) {
        try {
            if (isTitle) {
                View v = view.findViewById(android.R.id.title);
                if (v instanceof TextView) {
                    return ((TextView) v).getCurrentTextColor();
                }
            } else {
                TextView found = findFirstSecondaryText(view);
                if (found != null) {
                    return found.getCurrentTextColor();
                }
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static TextView findFirstSecondaryText(View view) {
        if (view instanceof TextView) {
            TextView tv = (TextView) view;
            if (tv.getId() != android.R.id.title && tv.getText() != null && tv.getText().length() > 0) {
                return tv;
            }
        } else if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                TextView r = findFirstSecondaryText(vg.getChildAt(i));
                if (r != null) {
                    return r;
                }
            }
        }
        return null;
    }

    private static void notifyRowHeightChanged(Object row) {
        if (row == null) {
            return;
        }
        try {
            XposedHelpers.callMethod(row, "notifyHeightChanged", "MotoAppLockSize", false);
        } catch (Throwable ignored) {
        }
    }

    private static int dp(View v, float dp) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, v.getResources().getDisplayMetrics()));
    }

    private static void captureContext(Context ctx) {
        if (ctx != null) {
            sysUiContextRef = new WeakReference<>(
                    ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx);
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
                boolean keepHiddenInGeneral = readSensitiveHiddenInGeneral(row);
                XposedHelpers.callMethod(row, "setSensitive", true, keepHiddenInGeneral);
                setPublicExpanderVisible(row, !TRACKER.getConfig().notifHideExpander);
                restyleRowPublicView(row, true);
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

    private static void restyleRowPublicView(Object row, boolean locked) {
        try {
            Object publicLayout = XposedHelpers.getObjectField(row, "mPublicLayout");
            if (publicLayout == null) {
                return;
            }
            Object childObj = XposedHelpers.getObjectField(publicLayout, "mContractedChild");
            if (childObj instanceof View) {
                updateCardOverlay((View) childObj, locked, row);
            }
        } catch (Throwable ignored) {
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
        boolean hideExpander = TRACKER.getConfig().notifHideExpander;
        for (Object row : rows) {
            if (row == null) {
                continue;
            }
            try {
                boolean locked = isRowLocked(row);
                if (locked) {
                    FORCED_ROWS.put(row, Boolean.TRUE);
                    boolean keepHiddenInGeneral = readSensitiveHiddenInGeneral(row);
                    XposedHelpers.callMethod(row, "setSensitive", true, keepHiddenInGeneral);
                    XposedHelpers.callMethod(row, "setHideSensitive", true, false, 0L, 0L);
                    XposedHelpers.callMethod(row, "setHideSensitiveForIntrinsicHeight", true);
                    setPublicExpanderVisible(row, !hideExpander);
                    restyleRowPublicView(row, true);
                } else if (Boolean.TRUE.equals(FORCED_ROWS.remove(row)) && !keyguardLocked) {
                    XposedHelpers.callMethod(row, "setSensitive", false, false);
                    XposedHelpers.callMethod(row, "setHideSensitive", false, false, 0L, 0L);
                    XposedHelpers.callMethod(row, "setHideSensitiveForIntrinsicHeight", false);
                    setPublicExpanderVisible(row, true);
                    restyleRowPublicView(row, false);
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

    private static boolean readSensitiveHiddenInGeneral(Object row) {
        try {
            return XposedHelpers.getBooleanField(row, "mSensitiveHiddenInGeneral");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setPublicExpanderVisible(Object row, boolean visible) {
        try {
            boolean current = XposedHelpers.getBooleanField(row, "mShowPublicExpander");
            if (current != visible) {
                XposedHelpers.setBooleanField(row, "mShowPublicExpander", visible);
                Object publicLayout = XposedHelpers.getObjectField(row, "mPublicLayout");
                if (publicLayout != null) {
                    XposedHelpers.callMethod(publicLayout, "updateExpandButtonsDuringLayout", visible, false);
                }
            }
        } catch (Throwable ignored) {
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
