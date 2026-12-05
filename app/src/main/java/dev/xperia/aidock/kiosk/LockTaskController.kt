package dev.xperia.aidock.kiosk

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.view.View
import dev.xperia.aidock.ui.HomeActivity

/**
 * Kiosk entry/exit:
 *  - device-owner path: self-allowlist in lock task, HOME feature, persistent
 *    preferred HOME, start lock task; [exitLockTask] (owner-authorized) stops
 *    lock task and opens android.settings.SETTINGS — Home returns to the dock.
 *  - non-owner path: IMMERSIVE_STICKY fullscreen only; no crash paths when
 *    the owner role is missing (every owner call is guarded).
 *
 * [enter] is idempotent — safe from onCreate and every onResume.
 */
object LockTaskController {

    fun enter(activity: Activity) {
        applyImmersive(activity)
        if (!isOwner(activity)) return // launcher mode: HOME filter still works
        val dpm = activity.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as? DevicePolicyManager ?: return
        val admin = ComponentName(activity, DeviceAdminReceiver::class.java)
        val pkg = activity.packageName
        runCatching {
            dpm.setLockTaskPackages(admin, arrayOf(pkg))
            if (Build.VERSION.SDK_INT >= 28) {
                // HOME key returns to the dock instead of being swallowed.
                dpm.setLockTaskFeatures(
                    admin, DevicePolicyManager.LOCK_TASK_FEATURE_HOME,
                )
            }
            val homeFilter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(
                admin, homeFilter,
                ComponentName(activity, HomeActivity::class.java),
            )
        }
        if (!isInLockTask(activity)) {
            runCatching { activity.startLockTask() }
        }
    }

    /** Owner-authorized exit: stop lock task, open system Settings. */
    fun exitLockTask(activity: Activity) {
        if (isOwner(activity) && isInLockTask(activity)) {
            runCatching { activity.stopLockTask() }
        }
        runCatching {
            activity.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
        }
    }

    fun applyImmersive(activity: Activity) {
        @Suppress("DEPRECATION")
        activity.window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        )
    }

    fun isOwner(context: Context): Boolean = runCatching {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as? DevicePolicyManager
        dpm?.isDeviceOwnerApp(context.packageName) == true
    }.getOrDefault(false)

    private fun isInLockTask(activity: Activity): Boolean = runCatching {
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE)
            as? ActivityManager
        am?.isInLockTaskMode == true
    }.getOrDefault(false)
}
