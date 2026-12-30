import 'dart:async';

import 'package:flint/common/preferences.dart';
import 'package:flint/library/library_plugin.dart';
import 'package:flint/library/model.dart';
import 'package:flint/plugins/service.dart';
import 'package:flutter/foundation.dart';

/// What a recycle of the :remote process has the app do: [stop] the tunnel
/// before the old process goes, and [restartCore] once the new one is up,
/// with the tunnel started again when it says so.
typedef CoreRecycle = ({
  Future<void> Function() stop,
  Future<void> Function(bool start) restartCore,
});

/// Ends the :remote process and brings up a fresh one, which loads the core
/// and what it reads from disk anew: a new core version, or a geo database
/// replaced under a running one (it keeps the file it loaded). With
/// [wasRunning] the VPN is stopped first, so no foreground tunnel is
/// orphaned, and started again; the profile is applied either way.
/// Until [keepsWish] is off, an app that dies meanwhile starts the tunnel at its
/// next launch; with it on, the caller ends that once it knows the outcome.
/// [via] stands in for the app's service in tests, where there is none.
Future<void> recycleRemote({
  required bool wasRunning,
  required CoreRecycle recycle,
  bool keepsWish = false,
  @visibleForTesting Service? via,
}) async {
  final svc = via ?? service;
  if (svc == null) return;
  if (wasRunning) {
    await preferences.setTunnelToResume(true);
    await recycle.stop();
  }
  // Only the deliberate kill reads as intentional: a crash of the new core
  // while it starts must still reach the crash handling.
  svc.swapInProgress = true;
  try {
    await svc.requestStop();
    await Future<void>.delayed(const Duration(milliseconds: 500));
  } finally {
    svc.swapInProgress = false;
  }
  // The fresh :remote holds no core state: a plain rebind would leave
  // initClash unsent and every setupConfig answering "not initialized".
  // Reconnect and init it the way a core restart does, which also restarts
  // the tunnel.
  await recycle.restartCore(wasRunning);
  if (wasRunning && !keepsWish) await preferences.setTunnelToResume(false);
}

// Keeps the [keep] newest installed versions per label plus the active one;
// deletes the rest. The APK-bundled default lives outside filesDir/libs and is
// never touched, so a reset target always survives.
Future<void> gcInstalledLibraries(String label, {int keep = 2}) async {
  final plugin = LibraryPlugin.instance;
  final installed =
      (await plugin.listInstalled()).where((e) => e.label == label).toList()
        ..sort((a, b) => compareLibraryVersions(b.version, a.version));
  final active = (await plugin.activeDirs())[label];
  final keepers = <String>{?active};
  for (final e in installed) {
    if (keepers.length >= keep) break;
    keepers.add(e.dir);
  }
  for (final e in installed) {
    if (!keepers.contains(e.dir)) {
      await plugin.deleteInstalled(e.dir);
    }
  }
}
