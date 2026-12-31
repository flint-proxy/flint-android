package io.github.oviron.flint.plugins

import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.github.oviron.flint.adb.AdbError
import io.github.oviron.flint.adb.AdbReply
import io.github.oviron.flint.common.Components
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

// Method names mirrored in lib/plugins/method_names.dart.
private object AdbMethod {
    const val LISTENING = "listening"
    const val RUN = "run"
}

// Hands the commands of adb (adb/AdbCommands.kt) to the app and brings back
// what it answers.
class AdbPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var channel: MethodChannel
    private val listening = CompletableDeferred<Unit>()
    private val waiting = ConcurrentHashMap.newKeySet<CompletableDeferred<String>>()

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = MethodChannel(binding.binaryMessenger, "${Components.PACKAGE_NAME}/adb")
        channel.setMethodCallHandler(this)
    }

    // Closed under a command: whether it was done is not known.
    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        val closed = AdbError("app_closed", "the app was closed before it answered")
        listening.completeExceptionally(closed)
        waiting.forEach { it.completeExceptionally(closed) }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (call.method != AdbMethod.LISTENING) return result.notImplemented()
        listening.complete(Unit)
        result.success(null)
    }

    // Waits for the app's start to be over; one that cannot end without the
    // person is an error.
    suspend fun ready() = AdbReply.check(run("ready", emptyMap(), null))

    // The answer of [command], a line of JSON.
    suspend fun run(command: String, params: Map<String, String>, input: String?): String {
        listening.await()
        val answer = CompletableDeferred<String>()
        waiting.add(answer)
        try {
            withContext(Dispatchers.Main) {
                channel.invokeMethod(
                    AdbMethod.RUN,
                    mapOf("command" to command, "params" to params, "input" to input),
                    object : MethodChannel.Result {
                        override fun success(result: Any?) {
                            answer.complete(result as String)
                        }

                        override fun error(code: String, message: String?, details: Any?) {
                            answer.completeExceptionally(AdbError("failed", message ?: code))
                        }

                        override fun notImplemented() {
                            answer.completeExceptionally(AdbError("failed", "the app does not know $command"))
                        }
                    },
                )
            }
            return answer.await()
        } finally {
            waiting.remove(answer)
        }
    }
}
