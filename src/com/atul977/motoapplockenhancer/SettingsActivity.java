package com.atul977.motoapplockenhancer;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ColorOS-inspired companion settings UI for Moto AppLock Enhancer.
 * Properly handles Android 15/16/17 edge-to-edge WindowInsets with pure framework views.
 */
public final class SettingsActivity extends Activity {
    private static final String AM_DESCRIPTOR = "android.app.IActivityManager";
    private static final int TX_GET_LOCKED_APPS = 291;
    private static final String SETTING_APP_LOCKER_ENABLED = "app_locker_enabled";

    private static final int COLOR_BG = Color.parseColor("#101216");
    private static final int COLOR_CARD = Color.parseColor("#1C1F26");
    private static final int COLOR_CARD_ALT = Color.parseColor("#252933");
    private static final int COLOR_PREVIEW_BG = Color.parseColor("#262A34");
    private static final int COLOR_ACCENT = Color.parseColor("#4F8BFF");
    private static final int COLOR_TEXT = Color.parseColor("#F1F3F6");
    private static final int COLOR_MUTED = Color.parseColor("#9AA1AE");
    private static final int COLOR_DIVIDER = Color.parseColor("#2A2E38");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MotoAppLockUI");
        t.setDaemon(true);
        return t;
    });

    private final List<AppEntry> allApps = new ArrayList<>();
    private final Set<String> lockedPackages = new HashSet<>();

    private boolean filterLockedOnly;
    private String searchQuery = "";
    private AppLockConfig config;

    private TextView statusSubtitle;
    private TextView relockValue;
    private TextView notifSizeValue;
    private TextView notifTextValue;
    private TextView recentsValue;
    private TextView chipLocked;
    private TextView chipAll;
    private LinearLayout appsContainer;
    private LinearLayout previewCardBox;
    private TextView previewTitle;
    private TextView previewSubtitle;
    private ImageView previewIcon;

    private static final class AppEntry {
        final String pkg;
        final String label;
        final Drawable icon;
        final boolean isSystem;

        AppEntry(String pkg, String label, Drawable icon, boolean isSystem) {
            this.pkg = pkg;
            this.label = label;
            this.icon = icon;
            this.isSystem = isSystem;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        config = AppLockConfig.loadLocal(this);
        buildUi();
        configureSystemBars();
        loadAppsAndLockState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshLockedAppsOnly();
    }

    @Override
    protected void onDestroy() {
        bg.shutdownNow();
        super.onDestroy();
    }

    private void configureSystemBars() {
        try {
            Window window = getWindow();
            if (window == null) {
                return;
            }
            window.setDecorFitsSystemWindows(false);
            window.getDecorView(); // ensure DecorView exists before getInsetsController()
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(
                        0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        } catch (Throwable ignored) {
        }
    }

    private void buildUi() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(COLOR_BG);

        // Safe-area inset wrapper so nothing ever draws under the status bar or gesture bar
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(14), dp(16), dp(28));
        scroll.addView(root);

        outer.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, 0);
            root.setPadding(dp(16), dp(14), dp(16), dp(28) + bars.bottom);
            return insets;
        });

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headerLp.topMargin = dp(6);
        headerLp.bottomMargin = dp(18);
        root.addView(header, headerLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleColLp.rightMargin = dp(12);
        header.addView(titleCol, titleColLp);

        TextView title = new TextView(this);
        title.setText("App Lock");
        title.setTextColor(COLOR_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        titleCol.addView(title);

        statusSubtitle = new TextView(this);
        statusSubtitle.setText("Loading Moto App Lock state...");
        statusSubtitle.setTextColor(COLOR_MUTED);
        statusSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusSubtitle.setPadding(0, dp(3), 0, 0);
        titleCol.addView(statusSubtitle);

        TextView motoBtn = new TextView(this);
        motoBtn.setText("Moto Secure");
        motoBtn.setTextColor(Color.WHITE);
        motoBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        motoBtn.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        motoBtn.setPadding(dp(15), dp(10), dp(15), dp(10));
        motoBtn.setBackground(roundRect(COLOR_ACCENT, dp(22)));
        motoBtn.setOnClickListener(v -> openMotoAppLock());
        header.addView(motoBtn);

        // Behavior Card
        root.addView(sectionHeader("LOCK BEHAVIOR"));
        LinearLayout behaviorCard = cardContainer();
        root.addView(behaviorCard);

        relockValue = new TextView(this);
        behaviorCard.addView(valueRow(
                "Relock apps",
                "When locked apps ask for password or fingerprint again",
                AppLockConfig.relockModeLabel(config.relockMode),
                relockValue,
                this::showRelockDialog));

        // Notification Privacy Card + Live Preview
        root.addView(sectionHeader("NOTIFICATION PRIVACY"));
        LinearLayout previewWrap = new LinearLayout(this);
        previewWrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams pwLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pwLp.bottomMargin = dp(10);
        root.addView(previewWrap, pwLp);

        previewCardBox = new LinearLayout(this);
        previewCardBox.setOrientation(LinearLayout.HORIZONTAL);
        previewCardBox.setGravity(Gravity.CENTER_VERTICAL);
        previewCardBox.setBackground(roundRect(COLOR_PREVIEW_BG, dp(22)));
        previewCardBox.setPadding(dp(16), dp(8), dp(16), dp(8));
        previewWrap.addView(previewCardBox);

        previewIcon = new ImageView(this);
        previewIcon.setImageResource(android.R.drawable.ic_lock_lock);
        previewIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams piLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        piLp.rightMargin = dp(14);
        previewCardBox.addView(previewIcon, piLp);

        LinearLayout pTextCol = new LinearLayout(this);
        pTextCol.setOrientation(LinearLayout.VERTICAL);
        pTextCol.setGravity(Gravity.CENTER_VERTICAL);
        previewCardBox.addView(pTextCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout pTopRow = new LinearLayout(this);
        pTopRow.setOrientation(LinearLayout.HORIZONTAL);
        pTopRow.setGravity(Gravity.CENTER_VERTICAL);
        pTextCol.addView(pTopRow);

        previewTitle = new TextView(this);
        previewTitle.setTextColor(COLOR_TEXT);
        previewTitle.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        previewTitle.setSingleLine(true);
        previewTitle.setEllipsize(TextUtils.TruncateAt.END);
        pTopRow.addView(previewTitle);

        TextView pTime = new TextView(this);
        pTime.setText("  •  Now");
        pTime.setTextColor(COLOR_MUTED);
        pTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        pTime.setSingleLine(true);
        pTopRow.addView(pTime);

        previewSubtitle = new TextView(this);
        previewSubtitle.setTextColor(COLOR_MUTED);
        previewSubtitle.setSingleLine(true);
        previewSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        pTextCol.addView(previewSubtitle);
        updateNotificationPreview();

        LinearLayout notifCard = cardContainer();
        root.addView(notifCard);

        notifCard.addView(switchRow(
                "Hide notification content",
                "Mask message text, sender, and avatars while locked",
                config.hideNotifications,
                checked -> saveBoolean(AppLockConfig.KEY_HIDE_NOTIFICATIONS, checked)));
        notifCard.addView(divider());

        notifCard.addView(switchRow(
                "Hide expand arrow",
                "Remove the chevron button on masked notification cards",
                config.notifHideExpander,
                checked -> saveBoolean(AppLockConfig.KEY_NOTIF_HIDE_EXPANDER, checked)));
        notifCard.addView(divider());

        notifSizeValue = new TextView(this);
        notifCard.addView(valueRow(
                "Notification card size",
                "Adjust card height and spacing between lines",
                AppLockConfig.notifSizeLabel(config.notifHeightMode),
                notifSizeValue,
                this::showNotifSizeDialog));
        notifCard.addView(divider());

        notifTextValue = new TextView(this);
        notifCard.addView(valueRow(
                "Notification text",
                "Customize title and subtitle shown while locked",
                formatNotifTextSummary(),
                notifTextValue,
                this::showNotifTextDialog));

        // Recents Privacy Card
        root.addView(sectionHeader("RECENT TASKS"));
        LinearLayout recentsCard = cardContainer();
        root.addView(recentsCard);

        recentsValue = new TextView(this);
        recentsCard.addView(valueRow(
                "Recents preview",
                "Hide or blur locked app thumbnails in Launcher",
                AppLockConfig.recentsModeLabel(config.recentsMode),
                recentsValue,
                this::showRecentsDialog));

        // System Apps Visibility Card
        root.addView(sectionHeader("APP LIST"));
        LinearLayout listOptsCard = cardContainer();
        root.addView(listOptsCard);

        listOptsCard.addView(switchRow(
                "Show system apps in Moto Secure",
                "Allow locking Photos, Play Store, Files, Chrome, Messages",
                config.showSystemApps,
                checked -> saveBoolean(AppLockConfig.KEY_SHOW_SYSTEM_APPS, checked)));

        // Protected Apps Manager Section
        root.addView(sectionHeader("MANAGE LOCKED APPS"));

        EditText searchBox = new EditText(this);
        searchBox.setHint("Search apps...");
        searchBox.setHintTextColor(COLOR_MUTED);
        searchBox.setTextColor(COLOR_TEXT);
        searchBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        searchBox.setSingleLine(true);
        searchBox.setPadding(dp(16), dp(12), dp(16), dp(12));
        searchBox.setBackground(roundRect(COLOR_CARD, dp(16)));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.bottomMargin = dp(10);
        root.addView(searchBox, searchLp);
        searchBox.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                searchQuery = s != null ? s.toString().trim().toLowerCase(Locale.ROOT) : "";
                renderAppsList();
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams chipRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipRowLp.bottomMargin = dp(10);
        root.addView(chipRow, chipRowLp);

        chipAll = makeFilterChip("All");
        chipAll.setOnClickListener(v -> {
            filterLockedOnly = false;
            updateFilterChips();
            renderAppsList();
        });
        chipRow.addView(chipAll);

        View spacer = new View(this);
        chipRow.addView(spacer, new LinearLayout.LayoutParams(dp(8), 1));

        chipLocked = makeFilterChip("Locked");
        chipLocked.setOnClickListener(v -> {
            filterLockedOnly = true;
            updateFilterChips();
            renderAppsList();
        });
        chipRow.addView(chipLocked);
        updateFilterChips();

        appsContainer = cardContainer();
        root.addView(appsContainer);

        TextView footNote = new TextView(this);
        footNote.setText(
                "Zero system_server hooks • Changes apply live.\n"
                        + "Enable scope for SystemUI, MotoSecureCore, and Launcher3 in Vector/LSPosed.");
        footNote.setTextColor(COLOR_MUTED);
        footNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        footNote.setLineSpacing(dp(2), 1.0f);
        footNote.setPadding(dp(6), dp(14), dp(6), dp(4));
        root.addView(footNote);

        outer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(outer);
    }

    private void updateNotificationPreview() {
        if (previewCardBox == null) {
            return;
        }
        int heightDp;
        float titleSp;
        float subSp;
        int gapDp;
        int iconDp;
        switch (config.notifHeightMode) {
            case AppLockConfig.NOTIF_SIZE_COMPACT:
                heightDp = 72;
                titleSp = 14.5f;
                subSp = 12.5f;
                gapDp = 3;
                iconDp = 36;
                break;
            case AppLockConfig.NOTIF_SIZE_SPACIOUS:
                heightDp = 96;
                titleSp = 16.5f;
                subSp = 14f;
                gapDp = 6;
                iconDp = 42;
                break;
            case AppLockConfig.NOTIF_SIZE_NORMAL:
            default:
                heightDp = 84;
                titleSp = 15.5f;
                subSp = 13.5f;
                gapDp = 4;
                iconDp = 40;
                break;
        }
        ViewGroup.LayoutParams lp = previewCardBox.getLayoutParams();
        if (lp == null) {
            lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp));
        } else {
            lp.height = dp(heightDp);
        }
        previewCardBox.setLayoutParams(lp);

        ViewGroup.LayoutParams ilp = previewIcon.getLayoutParams();
        if (ilp != null) {
            ilp.width = dp(iconDp);
            ilp.height = dp(iconDp);
            previewIcon.setLayoutParams(ilp);
        }

        previewTitle.setText(config.notifTitle);
        previewTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSp);

        if (config.notifSubtitle != null && !config.notifSubtitle.isEmpty()) {
            previewSubtitle.setVisibility(View.VISIBLE);
            previewSubtitle.setText(config.notifSubtitle);
            previewSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, subSp);
            LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) previewSubtitle.getLayoutParams();
            slp.topMargin = dp(gapDp);
            previewSubtitle.setLayoutParams(slp);
        } else {
            previewSubtitle.setVisibility(View.GONE);
        }
    }

    private TextView makeFilterChip(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        tv.setPadding(dp(16), dp(8), dp(16), dp(8));
        return tv;
    }

    private void updateFilterChips() {
        chipAll.setBackground(roundRect(!filterLockedOnly ? COLOR_ACCENT : COLOR_CARD_ALT, dp(18)));
        chipAll.setTextColor(!filterLockedOnly ? Color.WHITE : COLOR_MUTED);
        chipLocked.setBackground(roundRect(filterLockedOnly ? COLOR_ACCENT : COLOR_CARD_ALT, dp(18)));
        chipLocked.setTextColor(filterLockedOnly ? Color.WHITE : COLOR_MUTED);
    }

    private void showRelockDialog() {
        final String[] labels = new String[] {
                AppLockConfig.relockModeLabel(AppLockConfig.RELOCK_SCREEN_OFF),
                AppLockConfig.relockModeLabel(AppLockConfig.RELOCK_IMMEDIATE),
                AppLockConfig.relockModeLabel(AppLockConfig.RELOCK_15S),
                AppLockConfig.relockModeLabel(AppLockConfig.RELOCK_30S),
                AppLockConfig.relockModeLabel(AppLockConfig.RELOCK_1M),
                AppLockConfig.relockModeLabel(AppLockConfig.RELOCK_5M)
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Relock apps")
                .setSingleChoiceItems(labels, config.relockMode, (d, which) -> {
                    saveInt(AppLockConfig.KEY_RELOCK_MODE, which);
                    relockValue.setText(AppLockConfig.relockModeLabel(which));
                    d.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showNotifSizeDialog() {
        final String[] labels = new String[] {
                "Compact (72 dp)",
                "Normal (84 dp, recommended)",
                "Spacious (96 dp)"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Notification card size")
                .setSingleChoiceItems(labels, config.notifHeightMode, (d, which) -> {
                    saveInt(AppLockConfig.KEY_NOTIF_HEIGHT_MODE, which);
                    notifSizeValue.setText(AppLockConfig.notifSizeLabel(which));
                    updateNotificationPreview();
                    d.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showRecentsDialog() {
        final String[] labels = new String[] {
                AppLockConfig.recentsModeLabel(AppLockConfig.RECENTS_OFF),
                AppLockConfig.recentsModeLabel(AppLockConfig.RECENTS_HIDE),
                AppLockConfig.recentsModeLabel(AppLockConfig.RECENTS_BLUR)
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Recents preview")
                .setSingleChoiceItems(labels, config.recentsMode, (d, which) -> {
                    saveInt(AppLockConfig.KEY_RECENTS_MODE, which);
                    recentsValue.setText(AppLockConfig.recentsModeLabel(which));
                    d.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showNotifTextDialog() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(12), dp(20), dp(4));

        EditText titleInput = new EditText(this);
        titleInput.setHint("Title (e.g. Sensitive content)");
        titleInput.setText(config.notifTitle);
        titleInput.setSingleLine(true);
        layout.addView(titleInput);

        EditText subInput = new EditText(this);
        subInput.setHint("Subtitle (e.g. Tap to open)");
        subInput.setText(config.notifSubtitle);
        subInput.setSingleLine(true);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(8);
        layout.addView(subInput, subLp);

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Notification text")
                .setView(layout)
                .setPositiveButton("Save", (d, w) -> {
                    String t = titleInput.getText() != null ? titleInput.getText().toString().trim() : "";
                    String s = subInput.getText() != null ? subInput.getText().toString().trim() : "";
                    if (t.isEmpty()) {
                        t = AppLockConfig.DEFAULT_NOTIF_TITLE;
                    }
                    SharedPreferences.Editor ed = AppLockConfig.prefs(this).edit();
                    ed.putString(AppLockConfig.KEY_NOTIF_TITLE, t);
                    ed.putString(AppLockConfig.KEY_NOTIF_SUBTITLE, s);
                    ed.apply();
                    config = AppLockConfig.loadLocal(this);
                    notifTextValue.setText(formatNotifTextSummary());
                    updateNotificationPreview();
                    broadcastConfigChanged();
                })
                .setNeutralButton("Reset", (d, w) -> {
                    SharedPreferences.Editor ed = AppLockConfig.prefs(this).edit();
                    ed.putString(AppLockConfig.KEY_NOTIF_TITLE, AppLockConfig.DEFAULT_NOTIF_TITLE);
                    ed.putString(AppLockConfig.KEY_NOTIF_SUBTITLE, AppLockConfig.DEFAULT_NOTIF_SUBTITLE);
                    ed.apply();
                    config = AppLockConfig.loadLocal(this);
                    notifTextValue.setText(formatNotifTextSummary());
                    updateNotificationPreview();
                    broadcastConfigChanged();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String formatNotifTextSummary() {
        if (config.notifSubtitle.isEmpty()) {
            return config.notifTitle;
        }
        return config.notifTitle + " / " + config.notifSubtitle;
    }

    private void saveBoolean(String key, boolean value) {
        AppLockConfig.prefs(this).edit().putBoolean(key, value).apply();
        config = AppLockConfig.loadLocal(this);
        broadcastConfigChanged();
    }

    private void saveInt(String key, int value) {
        AppLockConfig.prefs(this).edit().putInt(key, value).apply();
        config = AppLockConfig.loadLocal(this);
        broadcastConfigChanged();
    }

    private void broadcastConfigChanged() {
        AppLockConfig.notifyChanged(this);
        try {
            Intent i = new Intent(AppLockConfig.ACTION_CONFIG_CHANGED);
            sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    private void openMotoAppLock() {
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName(
                    "com.motorola.motosecurecore",
                    "com.motorola.motosecurecore.activity.AppLockerActivity"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "Could not open Moto Secure App Lock", Toast.LENGTH_SHORT).show();
        }
    }

    private void loadAppsAndLockState() {
        bg.execute(() -> {
            Set<String> locked = queryLockedApps(0);
            boolean masterOn = isMasterEnabled();

            PackageManager pm = getPackageManager();
            Intent launchIntent = new Intent(Intent.ACTION_MAIN);
            launchIntent.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> resolved = pm.queryIntentActivities(launchIntent, 0);
            Set<String> seen = new HashSet<>();
            List<AppEntry> entries = new ArrayList<>();

            for (ResolveInfo ri : resolved) {
                if (ri == null || ri.activityInfo == null || ri.activityInfo.applicationInfo == null) {
                    continue;
                }
                ApplicationInfo ai = ri.activityInfo.applicationInfo;
                String pkg = ai.packageName;
                if (pkg == null || !seen.add(pkg)) {
                    continue;
                }
                if (ai.uid == 1000
                        || "com.motorola.motosecurecore".equals(pkg)
                        || "com.android.systemui".equals(pkg)
                        || AppLockConfig.MODULE_PKG.equals(pkg)) {
                    continue;
                }
                CharSequence labelCs = ai.loadLabel(pm);
                String label = labelCs != null ? labelCs.toString() : pkg;
                Drawable icon = ai.loadIcon(pm);
                boolean isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                entries.add(new AppEntry(pkg, label, icon, isSys));
            }

            Collections.sort(entries, Comparator.comparing(
                    a -> a.label.toLowerCase(Locale.ROOT)));

            mainHandler.post(() -> {
                allApps.clear();
                allApps.addAll(entries);
                lockedPackages.clear();
                lockedPackages.addAll(locked);
                updateStatusHeader(masterOn);
                renderAppsList();
            });
        });
    }

    private void refreshLockedAppsOnly() {
        bg.execute(() -> {
            Set<String> locked = queryLockedApps(0);
            boolean masterOn = isMasterEnabled();
            mainHandler.post(() -> {
                lockedPackages.clear();
                lockedPackages.addAll(locked);
                updateStatusHeader(masterOn);
                if (!allApps.isEmpty()) {
                    renderAppsList();
                }
            });
        });
    }

    private void updateStatusHeader(boolean masterOn) {
        if (!masterOn) {
            statusSubtitle.setText("Moto App Lock is turned off — tap Moto Secure");
        } else {
            statusSubtitle.setText("Active • " + lockedPackages.size() + " locked app"
                    + (lockedPackages.size() == 1 ? "" : "s"));
        }
        chipAll.setText("All (" + allApps.size() + ")");
        chipLocked.setText("Locked (" + lockedPackages.size() + ")");
    }

    private void renderAppsList() {
        if (appsContainer == null) {
            return;
        }
        appsContainer.removeAllViews();
        int shown = 0;
        for (AppEntry entry : allApps) {
            boolean isLocked = lockedPackages.contains(entry.pkg);
            if (filterLockedOnly && !isLocked) {
                continue;
            }
            if (!searchQuery.isEmpty()
                    && !entry.label.toLowerCase(Locale.ROOT).contains(searchQuery)
                    && !entry.pkg.toLowerCase(Locale.ROOT).contains(searchQuery)) {
                continue;
            }
            if (shown > 0) {
                appsContainer.addView(divider());
            }
            appsContainer.addView(appRow(entry, isLocked));
            shown++;
        }
        if (shown == 0) {
            TextView empty = new TextView(this);
            empty.setText(allApps.isEmpty() ? "Loading apps..." : "No matching apps");
            empty.setTextColor(COLOR_MUTED);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(16), dp(22), dp(16), dp(22));
            appsContainer.addView(empty);
        }
    }

    private View appRow(AppEntry entry, boolean isLocked) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));

        ImageView iconView = new ImageView(this);
        iconView.setImageDrawable(entry.icon);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        iconLp.rightMargin = dp(12);
        row.addView(iconView, iconLp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textColLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textColLp.rightMargin = dp(8);
        row.addView(textCol, textColLp);

        TextView labelView = new TextView(this);
        labelView.setText(entry.label);
        labelView.setTextColor(COLOR_TEXT);
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        labelView.setSingleLine(true);
        labelView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(labelView);

        TextView pkgView = new TextView(this);
        pkgView.setText(entry.isSystem ? entry.pkg + " • System" : entry.pkg);
        pkgView.setTextColor(COLOR_MUTED);
        pkgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        pkgView.setSingleLine(true);
        pkgView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        textCol.addView(pkgView);

        Switch sw = new Switch(this);
        sw.setChecked(isLocked);
        sw.setOnCheckedChangeListener((buttonView, checked) -> {
            if (checked) {
                lockedPackages.add(entry.pkg);
            } else {
                lockedPackages.remove(entry.pkg);
            }
            sendToggleLockedApp(entry.pkg, checked);
            updateStatusHeader(isMasterEnabled());
        });
        row.addView(sw);

        row.setOnClickListener(v -> sw.setChecked(!sw.isChecked()));
        return row;
    }

    private void sendToggleLockedApp(String pkg, boolean locked) {
        try {
            PendingIntent creatorPi = PendingIntent.getBroadcast(
                    this,
                    0,
                    new Intent(AppLockConfig.MODULE_PKG + ".CREATOR_PROOF").setPackage(getPackageName()),
                    PendingIntent.FLAG_IMMUTABLE);
            Intent intent = new Intent(AppLockConfig.ACTION_SET_LOCKED_APPS);
            intent.putExtra(AppLockConfig.EXTRA_CREATOR_PI, creatorPi);
            intent.putExtra(AppLockConfig.EXTRA_PACKAGE, pkg);
            intent.putExtra(AppLockConfig.EXTRA_LOCKED, locked);
            intent.putExtra(AppLockConfig.EXTRA_USER_ID, 0);
            sendBroadcast(intent);
        } catch (Throwable t) {
            Toast.makeText(this, "Failed to send lock change: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isMasterEnabled() {
        try {
            return Settings.System.getInt(getContentResolver(), SETTING_APP_LOCKER_ENABLED, 0) == 1;
        } catch (Throwable t) {
            return false;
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
            return new HashSet<>(list);
        } catch (Throwable t) {
            return Collections.emptySet();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static IBinder getActivityBinder() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method m = sm.getMethod("getService", String.class);
            return (IBinder) m.invoke(null, "activity");
        } catch (Throwable t) {
            return null;
        }
    }

    private TextView sectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COLOR_ACCENT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        tv.setLetterSpacing(0.06f);
        tv.setPadding(dp(6), dp(20), dp(6), dp(8));
        return tv;
    }

    private LinearLayout cardContainer() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(COLOR_CARD, dp(18)));
        return card;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(COLOR_DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.7f)));
        lp.leftMargin = dp(16);
        lp.rightMargin = dp(16);
        v.setLayoutParams(lp);
        return v;
    }

    private View switchRow(String title, String subtitle, boolean initial, OnToggleListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.rightMargin = dp(10);
        row.addView(col, colLp);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(COLOR_TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        col.addView(t);

        TextView s = new TextView(this);
        s.setText(subtitle);
        s.setTextColor(COLOR_MUTED);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        s.setPadding(0, dp(3), 0, 0);
        col.addView(s);

        Switch sw = new Switch(this);
        sw.setChecked(initial);
        sw.setOnCheckedChangeListener((b, c) -> listener.onToggle(c));
        row.addView(sw);

        row.setOnClickListener(v -> sw.setChecked(!sw.isChecked()));
        return row;
    }

    private View valueRow(
            String title,
            String subtitle,
            String initialValue,
            TextView valueTarget,
            Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(COLOR_TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        top.addView(t, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextColor(COLOR_MUTED);
        chevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        chevron.setPadding(dp(8), 0, 0, 0);
        top.addView(chevron);

        TextView s = new TextView(this);
        s.setText(subtitle);
        s.setTextColor(COLOR_MUTED);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        s.setPadding(0, dp(3), 0, 0);
        row.addView(s);

        valueTarget.setText(initialValue);
        valueTarget.setTextColor(COLOR_ACCENT);
        valueTarget.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        valueTarget.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        valueTarget.setPadding(0, dp(6), 0, 0);
        row.addView(valueTarget);

        row.setOnClickListener(v -> onClick.run());
        return row;
    }

    private GradientDrawable roundRect(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private interface OnToggleListener {
        void onToggle(boolean checked);
    }
}
