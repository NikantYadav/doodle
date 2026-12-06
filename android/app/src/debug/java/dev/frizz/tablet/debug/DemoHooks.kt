package dev.frizz.tablet.debug

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import java.io.File
import java.lang.ref.WeakReference

/** Debug-only: tracks the resumed activity so DemoReceiver can screenshot the window with PixelCopy (screencap is unusable on some emulators). */
class DemoHooks : ContentProvider() {
    companion object {
        @Volatile var top: WeakReference<Activity>? = null

        fun shot(name: String) {
            val act = top?.get() ?: return
            val v = act.window.decorView
            val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(act.window, bmp, { res ->
                if (res == PixelCopy.SUCCESS) {
                    val f = File(act.filesDir, "shots").apply { mkdirs() }.resolve("$name.png")
                    f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    Log.i("DemoHooks", "saved ${f.absolutePath}")
                } else Log.w("DemoHooks", "PixelCopy failed $res")
            }, Handler(Looper.getMainLooper()))
        }
    }

    override fun onCreate(): Boolean {
        (context!!.applicationContext as Application).registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { top = WeakReference(a) }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        return true
    }
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
