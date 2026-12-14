package org.neonkiosk

import android.app.Activity
import android.os.Bundle

/**
 * The persistent HOME activity. It has no UI: it starts the kiosk screen
 * ([HomeActivity]) and finishes.
 *
 * The kiosk screen is not the HOME activity itself, for this reason. The system
 * puts the activity that the Home button starts in a task of the home type, and
 * only the system can start an activity in that task. When the app starts the
 * same activity (lock again from the alarm, restart after a self-update), the
 * system makes a second task of the standard type. The phone then has two kiosk
 * tasks, and the first one that calls startLockTask() is the root locked task.
 * AdminActivity can be in the other one, and stopLockTask() from a task that is
 * not the root does not end lock task mode: admin mode would not open.
 *
 * With this trampoline, each path to the kiosk screen is a start from the app,
 * so the kiosk screen is always in the same standard task, and that task is
 * always the root locked task.
 */
class HomeTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(KioskState.kioskIntent(this))
        finish()
    }
}
