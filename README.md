# Moto AppLock Enhancer

Xposed module for **Motorola Hello UI (Android 15–17)** that upgrades Motorola's built-in **App Lock** into a full ColorOS / HyperOS-style experience — **without hooking `system_server`** (no reboot required for temp-root users).

## Features

1. **ColorOS-Style Companion Settings UI (`SettingsActivity`)**
   - Control relock timing, notification privacy, card spacing/height, custom notification text, Recents preview privacy, and system-app visibility live.
   - Manage locked apps directly with search and **All / Locked** filters (authenticated via `PendingIntent` creator proof over SystemUI's `MANAGE_ACTIVITY_TASKS` binder access), plus a one-tap shortcut to **Moto Secure**.

2. **Relock Timing (`com.android.systemui`)**
   - Choose when unlocked apps ask for your password/fingerprint again:
     - **When screen locks** (Moto default)
     - **Immediately on exit** (re-locks as soon as you switch away or go home)
     - **After 15 seconds / 30 seconds / 1 minute / 5 minutes**
   - Uses `TaskStackChangeListeners` + Moto's native `IActivityManager.lockAppLockByApp` IPC.

3. **Roomy, Dismissible Notification Privacy (`com.android.systemui`)**
   - Replaces locked app notification content with a customizable card (default: **`Sensitive content`** / **`Tap to open`**) with zero sender/message/avatar leaks.
   - **Compact / Normal / Spacious** card height & spacing presets so text is never congested.
   - Leaves `mSensitiveHiddenInGeneral` untouched so swipe-to-dismiss and **Clear all** keep working normally when unlocked.
   - Optionally hides the expand chevron while locked.

4. **Recents Preview Privacy (`com.motorola.launcher3`)**
   - **Hide preview (lock card)** using Motorola Launcher's native `Task.isAppLocked` lock-icon overlay, **Blur preview** using hardware `RenderEffect`, or **Show normally**.

5. **System Apps in Moto App Lock List (`com.motorola.motosecurecore`)**
   - Toggleable filter removing `FLAG_SYSTEM` exclusion in `AppLockerModelImpl.isManage(ApplicationInfo)` so launchable system apps (Photos, Play Store, Files, Chrome, Messages, Dialer, etc.) can be locked while core `uid == 1000` packages stay protected.

## Module Scope (Vector / LSPosed)

Enable the module and check:
- `com.motorola.motosecurecore`
- `com.android.systemui`
- `com.motorola.launcher3`

No `system_server` / Android System scope is needed.

## Building

Requires Android SDK (`ANDROID_HOME`) with `build-tools` + `platforms/android-*` and JDK 17:

```bash
./build.sh
```

Or build automatically via **GitHub Actions** (`Build APK` workflow).
