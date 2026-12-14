package org.neonkiosk

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/**
 * The pause state: admin mode is active and the kiosk is open until a deadline.
 *
 * Facts from the platform source (LockTaskController) that set this design:
 * - When a package leaves the lock task allowlist, the system terminates the
 *   locked tasks of that package. An empty allowlist would thus terminate the
 *   DPC task that runs AdminActivity.
 * - When the root locked task calls Activity.stopLockTask(), the system
 *   finishes all other locked tasks and leaves the root task alone.
 * - The DPC task is always the root locked task, because each lock task
 *   session starts with HomeActivity.startLockTask() before Neon starts, and
 *   because the phone has one kiosk task only (see HomeTrampolineActivity).
 *
 * Thus admin mode uses stopLockTask() and never changes the allowlist. A side
 * effect is that the system clears the Neon task.
 *
 * The deadline is in SystemClock.elapsedRealtime() together with
 * Settings.Global.BOOT_COUNT. Wall-clock time is not reliable: the clock of a
 * new phone jumps at the first NTP sync. The boot count makes a reboot end
 * admin mode with no receiver, because elapsed time starts again at zero.
 */
object KioskState {
    private const val TAG = "KioskState"

    /** A duration and a remaining time that mean "until the next reboot". */
    const val UNTIL_REBOOT = Long.MAX_VALUE

    /**
     * The intent that brings the kiosk screen to the front. Every start of
     * HomeActivity must use it, so that the phone has one kiosk task only. See
     * [HomeTrampolineActivity] for the reason.
     */
    fun kioskIntent(ctx: Context): Intent =
        Intent(ctx, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** -1 when the system does not have the setting. Callers then get "not paused". */
    fun bootCount(ctx: Context): Int =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun isPaused(ctx: Context): Boolean = remainingMs(ctx) > 0

    /** True from [pause] until [endPause] or [relock], also after the deadline. */
    fun hasPauseRecord(ctx: Context): Boolean = ctx.kioskPrefs().contains(PrefKeys.PAUSE_DEADLINE_ELAPSED_MS)

    /**
     * Time until the kiosk locks again: 0 when it is not paused, [UNTIL_REBOOT]
     * for a pause with no deadline.
     *
     * The state expires here, at the deadline, also when the alarm is late or
     * blocked.
     */
    fun remainingMs(ctx: Context): Long {
        val prefs = ctx.kioskPrefs()
        if (!prefs.contains(PrefKeys.PAUSE_DEADLINE_ELAPSED_MS)) return 0
        val boot = bootCount(ctx)
        if (boot < 0 || prefs.getInt(PrefKeys.PAUSE_BOOT_COUNT, -1) != boot) return 0
        val deadline = prefs.getLong(PrefKeys.PAUSE_DEADLINE_ELAPSED_MS, 0)
        if (deadline == UNTIL_REBOOT) return UNTIL_REBOOT
        return (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
    }

    /**
     * Leaves lock task mode for [durationMs] ([UNTIL_REBOOT] for no deadline).
     * [activity] must be in the HomeActivity task: only the root locked task can
     * stop the lock task session.
     *
     * A pause never shortens a pause that is already active. Thus an action
     * from the admin menu does not cancel "Exit kiosk until reboot".
     */
    fun pause(activity: Activity, durationMs: Long) {
        try {
            activity.stopLockTask()
        } catch (e: RuntimeException) {
            Log.w(TAG, "stopLockTask failed", e)
        }
        val now = SystemClock.elapsedRealtime()
        val requested = if (durationMs >= UNTIL_REBOOT - now) UNTIL_REBOOT else now + durationMs
        val remaining = remainingMs(activity)
        val current = when (remaining) {
            0L -> 0L
            UNTIL_REBOOT -> UNTIL_REBOOT
            else -> now + remaining
        }
        val deadline = maxOf(requested, current)
        writeDeadline(activity, deadline)
        // After the prefs: Policy reads the pause state to decide the status bar.
        // After stopLockTask: the system applies the stored "disabled" policy
        // again when lock task mode ends.
        Policy.applyStatusBar(activity)
        schedule(activity, deadline)
        Log.i(TAG, if (deadline == UNTIL_REBOOT) "Paused until reboot" else "Paused for ${(deadline - now) / 1000} s")
    }

    /** Moves the deadline of an active, timed pause by [durationMs]. */
    fun extend(ctx: Context, durationMs: Long) {
        val remaining = remainingMs(ctx)
        if (remaining == 0L || remaining == UNTIL_REBOOT) return
        val deadline = SystemClock.elapsedRealtime() + remaining + durationMs
        writeDeadline(ctx, deadline)
        schedule(ctx, deadline)
        Log.i(TAG, "Pause extended by ${durationMs / 1000} s")
    }

    /**
     * Removes the pause record and its alarm, if there is a record. HomeActivity
     * calls this when it sees that a pause expired. If the late alarm fired
     * afterward, it would restart the kiosk screen a second time.
     */
    fun endPause(ctx: Context) {
        if (!hasPauseRecord(ctx)) return
        ctx.kioskPrefs().edit()
            .remove(PrefKeys.PAUSE_BOOT_COUNT)
            .remove(PrefKeys.PAUSE_DEADLINE_ELAPSED_MS)
            .commit()
        alarmManager(ctx).cancel(relockIntent(ctx))
    }

    /** Ends admin mode and shows the kiosk screen, which starts lock task mode again. */
    fun relock(ctx: Context) {
        endPause(ctx)
        Policy.applyAll(ctx)
        try {
            // CLEAR_TASK also removes an AdminActivity that is open in the task.
            ctx.startActivity(kioskIntent(ctx).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK))
        } catch (e: RuntimeException) {
            // The system can block an activity start from the background. The
            // pause state is already cleared, so the next Home press locks.
            Log.w(TAG, "HomeActivity start failed", e)
        }
        Log.i(TAG, "Locked again")
    }

    private fun writeDeadline(ctx: Context, deadline: Long) {
        ctx.kioskPrefs().edit()
            .putInt(PrefKeys.PAUSE_BOOT_COUNT, bootCount(ctx))
            .putLong(PrefKeys.PAUSE_DEADLINE_ELAPSED_MS, deadline)
            .commit()
    }

    internal fun schedule(ctx: Context, deadline: Long) {
        val alarms = alarmManager(ctx)
        val intent = relockIntent(ctx)
        if (deadline == UNTIL_REBOOT) {
            // An alarm from an earlier timed pause must not end this one.
            alarms.cancel(intent)
        } else {
            // An inexact alarm gets a window of 75 percent of its delay: on
            // the S25, a 5 minute pause had a permitted delay of 3 min 45 s
            // more. The phone must not stay open that long after the countdown
            // shows zero. USE_EXACT_ALARM in the manifest permits this call.
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, intent)
            } catch (e: SecurityException) {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, intent)
            }
        }
    }

    private fun alarmManager(ctx: Context) = ctx.getSystemService(AlarmManager::class.java)

    private fun relockIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx,
        0,
        Intent(ctx, RelockReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

/** The alarm at the pause deadline. */
class RelockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // HomeActivity already ended this pause.
        if (!KioskState.hasPauseRecord(context)) return
        val remaining = KioskState.remainingMs(context)
        if (remaining == KioskState.UNTIL_REBOOT) return
        if (remaining > EARLY_TOLERANCE_MS) {
            // An alarm that was already on its way when "Extend" moved the deadline.
            KioskState.schedule(context, SystemClock.elapsedRealtime() + remaining)
            return
        }
        KioskState.relock(context)
    }

    private companion object {
        const val EARLY_TOLERANCE_MS = 2_000L
    }
}
