# Moto AppLock Enhancer

Xposed module for **Motorola Hello UI (Android 15–17)** that enhances Motorola's built-in **App Lock** without hooking `system_server` (no reboot required for temp-root users — restarting `com.motorola.motosecurecore` and `com.android.systemui` is enough).

## Features

1. **System Apps in Moto App Lock List (`com.motorola.motosecurecore`)**
   - Removes the `FLAG_SYSTEM` exclusion filter in `AppLockerModelImpl.isManage(ApplicationInfo)`.
   - Allows toggling launchable system apps such as **Google Photos, Chrome, Play Store, Files, Messages, Dialer**, etc., while still keeping `uid == 1000` system-core packages, keyboards, non-launchable services, and Moto Secure itself safely excluded.

2. **Hide Locked App Notification Contents (`com.android.systemui`)**
   - Automatically redacts notifications from apps protected by Moto App Lock whenever the app currently requires unlock (`!isUnlockAppLock(userId, pkg)`): hides message text, sender name, conversation avatar/profile photo, and replaces any app-supplied `Notification.publicVersion` override with a full-height `"Sensitive content"` / `"Tap to open"` card (HyperOS/ColorOS style).
   - Preserves swipe-to-dismiss and Clear All when the device is unlocked by leaving `mSensitiveHiddenInGeneral` untouched.
   - Hides the expand chevron on redacted cards while locked and syncs live with Motorola's `IActivityManager` App Lock state callbacks (`registerAppLockState`).

## Module Scope (Vector / LSPosed)

Enable the module and check ONLY:
- `com.motorola.motosecurecore`
- `com.android.systemui`

No `system_server` / Android System scope is needed.

## Building

Requires Android SDK (`ANDROID_HOME`) with `build-tools` + `platforms/android-*` and JDK 17:

```bash
./build.sh
```

Or build automatically via **GitHub Actions** (`Build APK` workflow).
