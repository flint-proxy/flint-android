package io.github.oviron.flint.adb

import android.app.ActivityManager
import android.net.VpnService
import io.github.oviron.flint.BuildConfig
import io.github.oviron.flint.RunState
import io.github.oviron.flint.Service
import io.github.oviron.flint.State
import io.github.oviron.flint.acceptedSnapshot
import io.github.oviron.flint.common.GlobalState
import io.github.oviron.flint.common.RunCause
import io.github.oviron.flint.networkrules.NetworkRulesController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

// The commands of adb (AdbProvider). What runs is asked and changed here, as
// the tile does it, with no Flutter; the profiles, the network rules and the
// servers are the app's own, in Dart (lib/adb/commands.dart), which runs
// without a screen for them when the app is closed (HeadlessEngine).
internal object AdbCommands {
    private const val ANSWER_MS = 120_000L
    private const val SETTLE_MS = 45_000L

    private val app get() = GlobalState.application

    suspend fun run(command: String, params: Map<String, String>): String = try {
        withTimeout(ANSWER_MS) {
            unknownPart(command, params)?.let { throw it }
            when (command) {
                "help" -> AdbReply.ok(adbHelp(app.packageName))
                "status" -> AdbReply.ok(status())
                "on" -> AdbReply.ok(turnOn())
                "off" -> AdbReply.ok(turnOff())
                else -> inApp(command, params)
            }
        }
    } catch (e: AdbError) {
        AdbReply.error(e.code, e.message.orEmpty())
    } catch (_: TimeoutCancellationException) {
        AdbReply.error("timeout", "no answer in ${ANSWER_MS / 1000} s; what was asked may still be done")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        GlobalState.log("adb $command: $e")
        AdbReply.error("failed", e.javaClass.simpleName)
    }

    private suspend fun inApp(command: String, params: Map<String, String>): String {
        val input = params["input"]?.let {
            AdbInput.take(app, it) ?: throw AdbError("no_input", "nothing was written to input/$it")
        }
        return HeadlessEngine.use { it.run(command, params - "input", input) }
    }

    private suspend fun status(): Map<String, Any?> {
        sync()
        val accepted = app.acceptedSnapshot()
        val on = State.runState == RunState.START
        return mapOf(
            "state" to when (State.runState) {
                RunState.START -> "on"
                RunState.PENDING -> "changing"
                RunState.STOP -> "off"
            },
            "since" to State.runTime.takeIf { on && it > 0 },
            "vpn" to accepted?.vpnOptions?.enable,
            "port" to accepted?.vpnOptions?.port,
            // As text: the number is past what JSON readers keep whole.
            "profile" to accepted?.profileId?.let { mapOf("id" to "$it", "name" to accepted.profileName) },
            "networkRules" to NetworkRulesController.status?.let {
                mapOf(
                    "network" to it.type.name.lowercase(),
                    "ssid" to it.ssid,
                    "rule" to it.ruleId,
                    "wants" to it.decision.name.lowercase(),
                    "override" to it.override?.name?.lowercase(),
                )
            },
            "version" to BuildConfig.VERSION_NAME,
        )
    }

    // What the service runs, without starting its process to hear that it runs
    // nothing.
    private suspend fun sync() {
        if (State.flutterEngine != null || !Service.isConnected && !remoteRuns()) return
        State.handleSyncState()
        if (State.runState == RunState.STOP && State.flutterEngine == null) Service.unbind()
    }

    private fun remoteRuns(): Boolean = app.getSystemService(ActivityManager::class.java)
        .runningAppProcesses.orEmpty().any { it.processName == "${app.packageName}:remote" }

    private suspend fun turnOn(): Map<String, Any?> {
        sync()
        if (State.runState == RunState.START) return status()
        // Nothing was run yet: the app builds the profile first, if there is one.
        // Opened with none, it has accepted its settings alone.
        if (app.acceptedSnapshot()?.profileId == null) HeadlessEngine.use { it.ready() }
        val options = app.acceptedSnapshot()?.takeIf { it.profileId != null }?.vpnOptions
            ?: throw AdbError("no_profile", "there is no profile to run; add one with profiles/add")
        if (options.enable && VpnService.prepare(app) != null) {
            throw AdbError(
                "consent_required",
                "Android has not let Flint run a VPN yet. Turn it on once in the app, or, where the phone " +
                    "lets adb do it: adb shell appops set ${app.packageName} ACTIVATE_VPN allow",
            )
        }
        move(on = true)
        return status()
    }

    private suspend fun turnOff(): Map<String, Any?> {
        sync()
        // Asked for with nothing running too: it ends a start still to come.
        move(on = false)
        return status()
    }

    // With the app open its own lane carries the wish out; without it State
    // does. The start itself comes after either has answered.
    private suspend fun move(on: Boolean) {
        val wanted = if (on) RunState.START else RunState.STOP
        if (State.flutterEngine != null) {
            HeadlessEngine.use { it.run(if (on) "on" else "off", emptyMap(), null) }
        } else if (on) {
            State.handleStartServiceAction(RunCause.User)
        } else {
            State.handleStopServiceAction(RunCause.User)
        }
        if (on) withTimeoutOrNull(START_BEGINS_MS) { State.runStateFlow.first { it.state != RunState.STOP } }
        val settled = withTimeoutOrNull(SETTLE_MS) {
            State.runStateFlow.first { it.state == wanted || on && it.state == RunState.STOP }.state
        }
        if (settled == wanted) return
        val why = if (on) Service.startError() else null
        throw AdbError(
            if (on) "start_failed" else "stop_failed",
            why?.takeIf { it.isNotEmpty() } ?: "Flint did not turn ${if (on) "on" else "off"}; its log says more",
        )
    }

    private const val START_BEGINS_MS = 5_000L
}
