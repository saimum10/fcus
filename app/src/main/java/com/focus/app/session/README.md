# session

`SessionEngine`: drives the session state machine (`domain.SessionMachine`), persists the
state, tracks time on the monotonic and wall clocks (`domain.SessionTiming`), recovers after
process death and restarts, runs schedules, and writes history.
Depends on `domain` interfaces only (never on `device` or `data` implementations directly);
the composition root (`FocusApplication`) injects the store, history, schedules, enforcer,
time source and wake scheduler.

Rules: everything runs under one mutex; Active is published only after the enforcer applied
the restriction and the state was stored; one session at a time; no overlap with schedules.

`RestrictionCoordinator` (Phase 5): the real `RestrictionEnforcer` and the `DeviceManagement`
the UI reads. Pure Kotlin over `DeviceControl`, `RestrictionJournal` and `InstalledAppsSource`.
Write-ahead journal, confirmed (never assumed) suspension, retrying release, loss detection,
start-up cleanup (`releaseIfNotApplied`).

Restart recovery: `RestrictionEnforcer.restore(plan)` re-establishes a running session after a restart; it may answer `Deferred` (Shizuku not started yet), which keeps the session `Active` and the journal untouched, and the engine retries on device changes, on every reconcile and on a back-off timer. `hasPendingRelease()` tells the engine that an earlier release could not finish, so it retries until the journal is clear. The engine also refreshes the stored last-seen time about once a minute. Session protection (fOCUS and Shizuku cannot be uninstalled, force-stopped or cleared) is on by default (`blockUninstall = true`).

Shell timer: after a successful `apply` the engine calls `RestrictionEnforcer.armShellTimer(remaining)` (at the start and after a restart); the coordinator arms it only at Shizuku level, restarts it in `check()` if it died or the app list changed, and stops it in `release()` (so an early end through recovery stops it too). Failing to start it never ends the session; `RestrictionStatus.shellTimer` reports it.
