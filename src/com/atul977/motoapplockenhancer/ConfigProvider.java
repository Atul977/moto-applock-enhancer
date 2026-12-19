package com.atul977.motoapplockenhancer;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * Read-only ContentProvider exposing user preferences to hooked processes
 * (SystemUI, MotoSecureCore, Launcher3) with instant ContentObserver notifications.
 */
public final class ConfigProvider extends ContentProvider {
    private static final String[] COLUMNS = new String[] {"ok"};

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(
            Uri uri,
            String[] projection,
            String selection,
            String[] selectionArgs,
            String sortOrder) {
        Context ctx = getContext();
        if (ctx == null) {
            return null;
        }
        AppLockConfig cfg = AppLockConfig.loadLocal(ctx);
        Bundle extras = new Bundle();
        extras.putBoolean(AppLockConfig.KEY_SHOW_SYSTEM_APPS, cfg.showSystemApps);
        extras.putBoolean(AppLockConfig.KEY_HIDE_NOTIFICATIONS, cfg.hideNotifications);
        extras.putString(AppLockConfig.KEY_NOTIF_TITLE, cfg.notifTitle);
        extras.putString(AppLockConfig.KEY_NOTIF_SUBTITLE, cfg.notifSubtitle);
        extras.putInt(AppLockConfig.KEY_NOTIF_HEIGHT_MODE, cfg.notifHeightMode);
        extras.putBoolean(AppLockConfig.KEY_NOTIF_HIDE_EXPANDER, cfg.notifHideExpander);
        extras.putInt(AppLockConfig.KEY_RELOCK_MODE, cfg.relockMode);
        extras.putInt(AppLockConfig.KEY_RECENTS_MODE, cfg.recentsMode);

        MatrixCursor cursor = new MatrixCursor(COLUMNS, 1) {
            @Override
            public Bundle getExtras() {
                return extras;
            }
        };
        cursor.addRow(new Object[] {1});
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd." + AppLockConfig.AUTHORITY;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
