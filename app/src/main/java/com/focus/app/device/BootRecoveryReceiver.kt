package com.focus.app.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Brings a running session back after the phone restarted, without waiting for the person to open fOCUS.
 *
 * Android starts the app process to deliver this broadcast, and `FocusApplication.onCreate` already starts the
 * restore. This receiver adds one thing: a WorkManager job that runs `SessionController.reconcile()` right now
 * and is retried by WorkManager if it fails, so the restore does not depend on how long this process lives.
 * `reconcile()` reads the stored session, works out the remaining time from the stored end time and the clocks,
 * re-applies the restrictions (Device Owner needs no Shizuku for that), or, if Shizuku is not running yet, keeps the
 * session and its recovery information until Shizuku is back.
 *
 * Listened for: BOOT_COMPLETED (after the first unlock, when fOCUS's storage can be read) and MY_PACKAGE_REPLACED
 * (an update restarts the process and clears its timers). The receiver is not exported.
 */
class BootRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                WorkManagerWakeScheduler.enqueueRecoveryNow(context)
        }
    }
}
