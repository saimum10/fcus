# device

Android platform adapters (PackageManager, UsageStatsManager, DevicePolicyManager,
Lock Task) implementing `domain` interfaces. Capability detection lives here.
Depends on `domain`.

- `PackageInstalledAppsSource`: launchable apps via `PackageManager` and the manifest
  `<queries>` (no `QUERY_ALL_PACKAGES`); detects the home, phone, emergency and settings
  apps for `ProtectionPolicy`; reports install/remove/update through a dynamically
  registered package-change receiver.
- `PackageAppIconSource`: renders icons to pixels with a small LRU cache.
- `AndroidTimeSource`: wall clock, `elapsedRealtime`, boot counter.
- `WorkManagerWakeScheduler` + `ReconcileWorker`: one unique, replaceable wake-up.
- `AndroidDeviceControl`: the only user of `DevicePolicyManager` (suspend apps, Lock Task
  allowlist, give up ownership) and `NotificationManager` (Do Not Disturb with save and
  restore of the previous state). Detects the deployment level on every call. Blocking
  calls: never on the main thread.
- `FocusDeviceAdminReceiver`: lets Android make fOCUS the Device Owner during provisioning;
  requests no policies and does nothing by itself.
- `ShizukuShell`: the only class that talks to Shizuku; runs `pm suspend` / `pm unsuspend` / `dumpsys package` with shell rights. Used by `AndroidDeviceControl` when fOCUS is not Device Owner but Shizuku is running and allowed.
- `BootRecoveryReceiver`: on `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` enqueues a WorkManager job (`session-boot-recovery`, separate from the end-of-session wake-up) that runs `reconcile()`; this is what resumes a running session after a restart, also at Device Owner level without Shizuku.
- Session protection in `AndroidDeviceControl.setUninstallBlocked`: Device Owner protects fOCUS and the Shizuku app per package (`setUninstallBlocked`, `setUserControlDisabledPackages` on Android 11+); Shizuku level uses the user-wide `no_uninstall_apps` / `no_control_apps` restrictions. Counts only when read back as requested.
- `NoRestrictionEnforcer`: the truthful stand-in with no engine (tests); unused by the app since Phase 5.
- Shell timer (inside `ShizukuShell`, Shizuku level only): a detached `setsid nohup` script running as the shell user un-suspends the apps at the end by itself, so removing fOCUS or stopping Shizuku does not leave them blocked. Counts on `/proc/uptime` (not the wall clock); files in `/data/local/tmp/focus_timer`. A reboot ends it (no shell boot hook). A Device Owner does not use it.
