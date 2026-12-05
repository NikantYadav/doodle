package dev.frizz.tablet.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.frizz.tablet.ui.MainActivity

/** Starts the assistant at boot. Also tries to bring the UI up: on Android 11 a mic service started from the
 *  background can be silenced until the app is in the foreground. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val a = intent.action
        if (a != Intent.ACTION_BOOT_COMPLETED && a != Intent.ACTION_MY_PACKAGE_REPLACED &&
            a != "android.intent.action.QUICKBOOT_POWERON") return
        Log.i("BootReceiver", "boot: starting assistant")
        AssistantService.start(context)
        try {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w("BootReceiver", "cannot launch UI from background: ${e.message}")
        }
    }
}
