package com.atul977.motoapplockenhancer;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * Shared configuration contract between the ColorOS-style settings UI and all hooked processes
 * (com.motorola.motosecurecore, com.android.systemui, com.motorola.launcher3).
 */
final class AppLockConfig {
    static final String MODULE_PKG = "com.atul977.motoapplockenhancer";
    static final String AUTHORITY = MODULE_PKG + ".config";
    static final Uri CONFIG_URI = Uri.parse("content://" + AUTHORITY + "/prefs");
    static final String PREFS_NAME = "applock_enhancer_prefs";

    static final String ACTION_CONFIG_CHANGED = MODULE_PKG + ".ACTION_CONFIG_CHANGED";
    static final String ACTION_SET_LOCKED_APPS = MODULE_PKG + ".ACTION_SET_LOCKED_APPS";
    static final String EXTRA_CREATOR_PI = "creator_pi";
    static final String EXTRA_PACKAGE = "package";
    static final String EXTRA_LOCKED = "locked";
    static final String EXTRA_USER_ID = "user_id";

    // Preference keys
    static final String KEY_SHOW_SYSTEM_APPS = "show_system_apps";
    static final String KEY_HIDE_NOTIFICATIONS = "hide_notifications";
    static final String KEY_NOTIF_TITLE = "notif_title";
    static final String KEY_NOTIF_SUBTITLE = "notif_subtitle";
    static final String KEY_NOTIF_HEIGHT_MODE = "notif_height_mode";
    static final String KEY_NOTIF_HIDE_EXPANDER = "notif_hide_expander";
    static final String KEY_RELOCK_MODE = "relock_mode";
    static final String KEY_RECENTS_MODE = "recents_mode";

    // Notification card size presets
    static final int NOTIF_SIZE_COMPACT = 0;
    static final int NOTIF_SIZE_NORMAL = 1;
    static final int NOTIF_SIZE_SPACIOUS = 2;

    // Relock timing modes
    static final int RELOCK_SCREEN_OFF = 0;
    static final int RELOCK_IMMEDIATE = 1;
    static final int RELOCK_15S = 2;
    static final int RELOCK_30S = 3;
    static final int RELOCK_1M = 4;
    static final int RELOCK_5M = 5;

    // Recents preview privacy modes
    static final int RECENTS_OFF = 0;
    static final int RECENTS_HIDE = 1;
    static final int RECENTS_BLUR = 2;

    static final String DEFAULT_NOTIF_TITLE = "Sensitive content";
    static final String DEFAULT_NOTIF_SUBTITLE = "Tap to open";

    // Snapshot loaded atomically for hook hot paths
    final boolean showSystemApps;
    final boolean hideNotifications;
    final String notifTitle;
    final String notifSubtitle;
    final int notifHeightMode;
    final boolean notifHideExpander;
    final int relockMode;
    final int recentsMode;

    private AppLockConfig(
            boolean showSystemApps,
            boolean hideNotifications,
            String notifTitle,
            String notifSubtitle,
            int notifHeightMode,
            boolean notifHideExpander,
            int relockMode,
            int recentsMode) {
        this.showSystemApps = showSystemApps;
        this.hideNotifications = hideNotifications;
        this.notifTitle = (notifTitle == null || notifTitle.trim().isEmpty())
                ? DEFAULT_NOTIF_TITLE : notifTitle.trim();
        this.notifSubtitle = notifSubtitle == null ? DEFAULT_NOTIF_SUBTITLE : notifSubtitle.trim();
        this.notifHeightMode = notifHeightMode;
        this.notifHideExpander = notifHideExpander;
        this.relockMode = relockMode;
        this.recentsMode = recentsMode;
    }

    static AppLockConfig defaults() {
        return new AppLockConfig(
                true,
                true,
                DEFAULT_NOTIF_TITLE,
                DEFAULT_NOTIF_SUBTITLE,
                NOTIF_SIZE_NORMAL,
                true,
                RELOCK_SCREEN_OFF,
                RECENTS_HIDE);
    }

    long getRelockDelayMs() {
        switch (relockMode) {
            case RELOCK_IMMEDIATE:
                return 0L;
            case RELOCK_15S:
                return 15_000L;
            case RELOCK_30S:
                return 30_000L;
            case RELOCK_1M:
                return 60_000L;
            case RELOCK_5M:
                return 300_000L;
            case RELOCK_SCREEN_OFF:
            default:
                return -1L;
        }
    }

    static AppLockConfig loadLocal(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return new AppLockConfig(
                sp.getBoolean(KEY_SHOW_SYSTEM_APPS, true),
                sp.getBoolean(KEY_HIDE_NOTIFICATIONS, true),
                sp.getString(KEY_NOTIF_TITLE, DEFAULT_NOTIF_TITLE),
                sp.getString(KEY_NOTIF_SUBTITLE, DEFAULT_NOTIF_SUBTITLE),
                sp.getInt(KEY_NOTIF_HEIGHT_MODE, NOTIF_SIZE_NORMAL),
                sp.getBoolean(KEY_NOTIF_HIDE_EXPANDER, true),
                sp.getInt(KEY_RELOCK_MODE, RELOCK_SCREEN_OFF),
                sp.getInt(KEY_RECENTS_MODE, RECENTS_HIDE));
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    static void notifyChanged(Context ctx) {
        try {
            ctx.getContentResolver().notifyChange(CONFIG_URI, null);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Queries the module's exported ContentProvider from a hooked system process.
     * Falls back to defaults if the provider isn't reachable yet.
     */
    static AppLockConfig loadRemote(Context ctx) {
        if (ctx == null) {
            return defaults();
        }
        ContentResolver cr = ctx.getContentResolver();
        Cursor c = null;
        try {
            c = cr.query(CONFIG_URI, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                Bundle extras = c.getExtras();
                if (extras != null) {
                    return new AppLockConfig(
                            extras.getBoolean(KEY_SHOW_SYSTEM_APPS, true),
                            extras.getBoolean(KEY_HIDE_NOTIFICATIONS, true),
                            extras.getString(KEY_NOTIF_TITLE, DEFAULT_NOTIF_TITLE),
                            extras.getString(KEY_NOTIF_SUBTITLE, DEFAULT_NOTIF_SUBTITLE),
                            extras.getInt(KEY_NOTIF_HEIGHT_MODE, NOTIF_SIZE_NORMAL),
                            extras.getBoolean(KEY_NOTIF_HIDE_EXPANDER, true),
                            extras.getInt(KEY_RELOCK_MODE, RELOCK_SCREEN_OFF),
                            extras.getInt(KEY_RECENTS_MODE, RECENTS_HIDE));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return defaults();
    }

    static String relockModeLabel(int mode) {
        switch (mode) {
            case RELOCK_IMMEDIATE:
                return "Immediately on exit";
            case RELOCK_15S:
                return "After 15 seconds";
            case RELOCK_30S:
                return "After 30 seconds";
            case RELOCK_1M:
                return "After 1 minute";
            case RELOCK_5M:
                return "After 5 minutes";
            case RELOCK_SCREEN_OFF:
            default:
                return "When screen locks";
        }
    }

    static String notifSizeLabel(int mode) {
        switch (mode) {
            case NOTIF_SIZE_COMPACT:
                return "Compact";
            case NOTIF_SIZE_SPACIOUS:
                return "Spacious";
            case NOTIF_SIZE_NORMAL:
            default:
                return "Normal";
        }
    }

    static String recentsModeLabel(int mode) {
        switch (mode) {
            case RECENTS_OFF:
                return "Show normally";
            case RECENTS_BLUR:
                return "Blur preview";
            case RECENTS_HIDE:
            default:
                return "Hide preview (lock card)";
        }
    }
}
