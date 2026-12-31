package io.github.oviron.flint

import io.flutter.embedding.engine.FlutterEngine
import io.github.oviron.flint.common.GlobalState
import io.github.oviron.flint.plugins.AdbPlugin
import io.github.oviron.flint.plugins.AppPlugin
import io.github.oviron.flint.plugins.FilePlugin
import io.github.oviron.flint.plugins.LibraryPlugin
import io.github.oviron.flint.plugins.NetworkRulesPlugin
import io.github.oviron.flint.plugins.QrScannerPlugin
import io.github.oviron.flint.plugins.ServicePlugin
import io.github.oviron.flint.plugins.TelemetryPlugin
import io.github.oviron.flint.plugins.TilePlugin
import io.github.oviron.flint.plugins.TransferPlugin
import io.github.oviron.flint.plugins.UpdatePlugin
import kotlinx.coroutines.launch

// The app's engine, on the screen (MainActivity) or without one
// (adb/HeadlessEngine.kt): one at a time in the process.
internal fun attachFlint(engine: FlutterEngine) {
    // Taken over from adb, it has them already.
    if (State.flutterEngine === engine) return
    engine.plugins.add(AppPlugin())
    engine.plugins.add(ServicePlugin())
    engine.plugins.add(TilePlugin())
    engine.plugins.add(NetworkRulesPlugin())
    engine.plugins.add(LibraryPlugin())
    engine.plugins.add(TransferPlugin())
    engine.plugins.add(UpdatePlugin())
    engine.plugins.add(FilePlugin())
    engine.plugins.add(QrScannerPlugin())
    engine.plugins.add(TelemetryPlugin())
    engine.plugins.add(AdbPlugin())
    State.flutterEngine = engine
}

// [engine] goes; one that took its place meanwhile, of a second screen, stays.
internal fun detachFlint(engine: FlutterEngine?) {
    if (State.flutterEngine !== engine) return
    GlobalState.launch {
        Service.setEventListener(null)
    }
    State.flutterEngine = null
}
