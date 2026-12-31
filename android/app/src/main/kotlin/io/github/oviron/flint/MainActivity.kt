package io.github.oviron.flint

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import io.github.oviron.flint.adb.HeadlessEngine
import io.github.oviron.flint.common.isPirateIconEnabled
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class MainActivity : FlutterActivity(),
    CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default) {

    private var lastTaskDescription: ActivityManager.TaskDescription? = null
    private var cachedPirateIcon: Boolean? = null
    private var cachedTaskIcon: Bitmap? = null

    private fun taskIconBitmap(pirate: Boolean): Bitmap? {
        if (cachedPirateIcon != pirate || cachedTaskIcon == null) {
            cachedPirateIcon = pirate
            cachedTaskIcon = AppIconHelper.renderLauncherIconBitmap(this, pirate)
        }
        return cachedTaskIcon
    }

    fun refreshTaskIcon(pirate: Boolean) {
        val desc = AppIconHelper.withTaskIcon(lastTaskDescription, taskIconBitmap(pirate)) ?: return
        runCatching { super.setTaskDescription(desc) }
    }

    override fun setTaskDescription(taskDescription: ActivityManager.TaskDescription?) {
        val pirate = cachedPirateIcon ?: isPirateIconEnabled()
        val bitmap = taskIconBitmap(pirate)
        @Suppress("DEPRECATION")
        if (bitmap == null || taskDescription?.icon === bitmap) {
            super.setTaskDescription(taskDescription)
            return
        }
        lastTaskDescription = taskDescription
        val enriched = AppIconHelper.withTaskIcon(taskDescription, bitmap)
        super.setTaskDescription(enriched ?: taskDescription)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshTaskIcon(isPirateIconEnabled())
        reapplyInsetsOnImeControl()
    }

    // A keyboard that goes down while the launcher or another app is in front
    // sends Flint's window no insets: Flutter keeps the keyboard's height after
    // Flint comes back and lays pages out around a keyboard that is not there.
    // The window takes the keyboard's control back when it is in front again;
    // the insets it has then are handed to Flutter once more.
    private fun reapplyInsetsOnImeControl() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val decor = window.decorView
        decor.windowInsetsController?.addOnControllableInsetsChangedListener { _, types ->
            if (types and WindowInsets.Type.ime() != 0) decor.post { decor.requestApplyInsets() }
        }
    }

    // One a command of adb started without a screen, with what it holds.
    override fun provideFlutterEngine(context: Context): FlutterEngine? = HeadlessEngine.take()

    // Its engine goes with the screen, unless a command of adb is still on it.
    override fun shouldDestroyEngineWithHost() = !engineKept

    private var engineKept = false

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        attachFlint(flutterEngine)
    }

    override fun onDestroy() {
        engineKept = HeadlessEngine.keep(flutterEngine)
        if (!engineKept) detachFlint(flutterEngine)
        cachedTaskIcon = null
        cachedPirateIcon = null
        lastTaskDescription = null
        super.onDestroy()
    }
}
