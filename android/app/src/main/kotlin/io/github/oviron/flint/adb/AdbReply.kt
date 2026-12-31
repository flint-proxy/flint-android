package io.github.oviron.flint.adb

import io.github.oviron.flint.common.gson

// What a command answers: {"ok":true,"result":…} or
// {"ok":false,"error":{"code":…,"message":…}}, on one line.
internal object AdbReply {
    fun ok(result: Any?): String = gson.toJson(mapOf("ok" to true, "result" to result))

    fun error(code: String, message: String): String =
        gson.toJson(mapOf("ok" to false, "error" to mapOf("code" to code, "message" to message)))
}

// A command that cannot be done, and why, in words for whoever asked.
internal class AdbError(val code: String, message: String) : Exception(message)
