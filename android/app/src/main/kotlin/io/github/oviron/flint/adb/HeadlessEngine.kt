package io.github.oviron.flint.adb

import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor.DartEntrypoint
import io.github.oviron.flint.RunState
import io.github.oviron.flint.Service
import io.github.oviron.flint.State
import io.github.oviron.flint.attachFlint
import io.github.oviron.flint.common.GlobalState
import io.github.oviron.flint.detachFlint
import io.github.oviron.flint.plugin
import io.github.oviron.flint.plugins.AdbPlugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The app without a screen, for a command that needs it while it is closed:
// the same main(), told it is not seen (lib/common/shown.dart), so there is
// one way to start and one owner of the profiles. A screen that opens
// meanwhile takes this engine over (MainActivity); left alone, it goes a
// little after the last command, as commands come a few at a time.
//
// The fields are the main thread's.
internal object HeadlessEngine {
    private const val KEPT_MS = 20_000L

    // Heard by main() (lib/main.dart).
    private const val HEADLESS = "headless"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var engine: FlutterEngine? = null
    private var users = 0
    private var leaving: Job? = null

    // Runs [body] with the app's side of the commands: the open app's, or this
    // engine's, kept until [body] ends.
    suspend fun <T> use(body: suspend (AdbPlugin) -> T): T {
        val plugin = withContext(Dispatchers.Main.immediate) {
            users++
            leaving?.cancel()
            (State.flutterEngine ?: start()).plugin<AdbPlugin>()
        }
        try {
            return body(plugin ?: throw AdbError("app_closed", "the app is closing; ask again"))
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                users--
                if (users == 0 && engine != null) leaveSoon()
            }
        }
    }

    // For the screen that opens: the engine is its own from here.
    fun take(): FlutterEngine? = engine.also {
        engine = null
        leaving?.cancel()
    }

    // From a screen that goes: true while commands run on its engine, which
    // then stays without a screen until they are done.
    fun keep(left: FlutterEngine?): Boolean {
        if (users == 0 || left == null || State.flutterEngine !== left) return false
        engine = left
        return true
    }

    private fun start(): FlutterEngine = FlutterEngine(GlobalState.application).also {
        GlobalState.log("the app starts without a screen, for adb")
        engine = it
        attachFlint(it)
        // Not in front: it draws nothing and polls nothing.
        it.lifecycleChannel.appIsPaused()
        it.dartExecutor.executeDartEntrypoint(DartEntrypoint.createDefault(), listOf(HEADLESS))
    }

    private fun leaveSoon() {
        leaving = scope.launch {
            do delay(KEPT_MS) while (State.runState == RunState.PENDING)
            val left = take() ?: return@launch
            detachFlint(left)
            left.destroy()
            // With nothing running, the service's process has no more to do either.
            if (State.runState == RunState.STOP) Service.unbind()
            GlobalState.log("the app without a screen is gone")
        }
    }
}
