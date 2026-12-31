import 'package:flint/controllers/run_controller.dart';
import 'package:flint/common/common.dart';
import 'package:flint/enum/enum.dart';
import 'package:flint/library/library_plugin.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/releases_client.dart';
import 'package:flint/library/swap.dart';
import 'package:flint/providers/core_failure.dart';
import 'package:flint/providers/profile_refusal.dart';
import 'package:flint/providers/providers.dart';
import 'package:dio/dio.dart' show CancelToken;
import 'package:flutter/foundation.dart' show visibleForTesting;
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:path_provider/path_provider.dart';

final libraryExpectedAbiProvider = FutureProvider<Map<String, int?>>(
  (ref) => LibraryPlugin.instance.expectedBridgeAbi(),
);

final libraryDeviceAbiProvider = FutureProvider<String>(
  (ref) => LibraryPlugin.instance.deviceAbi(),
);

final libraryBundledVersionsProvider = FutureProvider<Map<String, String>>(
  (ref) => LibraryPlugin.instance.bundledVersions(),
);

final selectedEngineProvider = FutureProvider<String>(
  (ref) => LibraryPlugin.instance.selectedEngine(),
);

/// Which core label UI screens and Home notices should target: the running
/// core when connected, otherwise the selected engine when available.
String activeCoreLabel({
  required RunningCore? running,
  String? selectedEngine,
}) => running?.label ?? selectedEngine ?? kLibMihomo;

/// The Concord to offer: the newest release this app can run. Until the list
/// of releases is there, or when it cannot be had, the one this app was built
/// with; null in a build made without one. An app that carries Concord updates
/// it with itself, as it does mihomo, and asks for no list.
final concordReleaseProvider = FutureProvider<LibraryRelease?>((ref) async {
  final abi = (await ref.watch(libraryExpectedAbiProvider.future))[kLibConcord];
  final deviceAbi = await ref.watch(libraryDeviceAbiProvider.future);
  final bundled = await ref.watch(libraryBundledVersionsProvider.future);
  if ((bundled[kLibConcord] ?? '').isEmpty) {
    final listed = newestRelease(
      ref.watch(libraryReleasesProvider(kLibConcord)).value ?? const [],
      expectedAbi: abi,
      deviceAbi: deviceAbi,
    );
    if (listed != null) return listed;
  }
  final pinned = await LibraryPlugin.instance.pinnedConcord();
  if (pinned.version.isEmpty || abi == null) return null;
  return LibraryRelease.concord(
    version: pinned.version,
    sha256: pinned.sha256,
    sizeBytes: pinned.sizeBytes,
    bridgeAbi: abi,
    deviceAbi: deviceAbi,
  );
});

final installedLibrariesProvider = FutureProvider<List<InstalledLibrary>>(
  (ref) => LibraryPlugin.instance.listInstalled(),
);

final activeLibraryDirsProvider = FutureProvider<Map<String, String?>>(
  (ref) => LibraryPlugin.instance.activeDirs(),
);

// Re-read on each connect: a swap or a crash brings up a new :remote.
final runningCoreProvider = FutureProvider<RunningCore?>((ref) async {
  final connected = ref.watch(
    coreStatusProvider.select((s) => s == CoreStatus.connected),
  );
  if (!connected) return null;
  return LibraryPlugin.instance.runningCore();
});

final libraryReleasesProvider =
    FutureProvider.family<List<LibraryRelease>, String>(
      (ref, label) => ReleasesClient().fetch(label),
    );

final libraryControllerProvider = NotifierProvider<LibraryController, void>(
  LibraryController.new,
);

class LibraryController extends Notifier<void> {
  // Installs in flight, by core and version. The controller outlives the
  // screen: leaving it mid-download and asking for the same version again
  // joins the running install instead of starting a second one on the same
  // temporary files, which the first one's cleanup would delete.
  final Map<String, Future<void>> _installs = {};

  @override
  void build() {}

  Future<void> downloadAndInstall(
    LibraryRelease rel, {
    void Function(int received, int total)? onProgress,
    CancelToken? cancelToken,
  }) {
    final key = '${rel.label}-v${rel.version}';
    // Held until the cleanup of [fetchAndInstall] is over. The callback
    // must not return the removed future: whenComplete would wait for it.
    return _installs[key] ??=
        fetchAndInstall(
          rel,
          onProgress: onProgress,
          cancelToken: cancelToken,
        ).whenComplete(() {
          _installs.remove(key);
        });
  }

  /// Downloads [rel], installs it and clears its temporary files.
  @visibleForTesting
  Future<void> fetchAndInstall(
    LibraryRelease rel, {
    void Function(int received, int total)? onProgress,
    CancelToken? cancelToken,
  }) async {
    final tmp = (await getTemporaryDirectory()).path;
    try {
      final files = await ReleasesClient().download(
        rel,
        tmp,
        onProgress: onProgress,
        cancelToken: cancelToken,
      );
      await LibraryPlugin.instance.installFromAar(
        aarPath: files.aar,
        ascPath: files.asc,
        sigPath: files.sig,
        sha256: rel.sha256,
        label: rel.label,
        version: rel.version,
        bridgeAbi: rel.bridgeAbi,
      );
    } finally {
      await ReleasesClient.discard(rel, tmp);
    }
    ref.invalidate(installedLibrariesProvider);
  }

  /// Runs [next] from now on, in a fresh core process. When it does not run, or
  /// the tunnel does not come up with it, the core before is brought back and
  /// [CoreDidNotStart] says why.
  Future<void> change(CorePick next, {required bool wasRunning}) async {
    final before = await inUse();
    // With the tunnel off nothing is left to settle, an older change included.
    await preferences.setCoreChange(
      wasRunning ? CoreChange(before: before, next: next).toJson() : null,
    );
    await _settle(
      before: before,
      next: next,
      wasRunning: wasRunning,
      reason: () => _tryRun(next, wasRunning: wasRunning),
    );
  }

  /// Settles a [change] the app died in, once the launch has started the tunnel
  /// with whichever core was picked by then.
  Future<void> settleInterrupted(CoreChange change) => _settle(
    before: change.before,
    next: change.next,
    wasRunning: true,
    reason: () async {
      final reason = await _failure(change.next, wasRunning: true);
      // Died before the pick was written, or with the core before back.
      if (reason != null &&
          await selected() == change.before &&
          await _failure(change.before, wasRunning: true) == null) {
        return null;
      }
      return reason;
    },
  );

  Future<void> _settle({
    required CorePick before,
    required CorePick next,
    required bool wasRunning,
    required Future<String?> Function() reason,
  }) async {
    try {
      final failure = await reason();
      if (failure == null) return;
      commonPrint.log('$next did not start: $failure');
      final back =
          await _runsAlready(before, wasRunning: wasRunning) ||
          await _tryRun(before, wasRunning: wasRunning) == null;
      throw CoreDidNotStart(next, failure, restored: back);
    } finally {
      if (wasRunning) {
        await preferences.setTunnelToResume(false);
        await preferences.setCoreChange(null);
      }
      ref.invalidate(selectedEngineProvider);
      ref.invalidate(activeLibraryDirsProvider);
      ref.invalidate(installedLibrariesProvider);
      ref.invalidate(runningCoreProvider);
    }
  }

  // Whatever goes wrong once the pick is written is a core that did not start.
  Future<String?> _tryRun(CorePick pick, {required bool wasRunning}) async {
    try {
      await _pick(pick);
      await recycle(wasRunning: wasRunning);
    } catch (e) {
      return errorText(e);
    }
    return _failure(pick, wasRunning: wasRunning);
  }

  // Its stand-in may be the core before, with the tunnel up: then only the pick
  // is written.
  Future<bool> _runsAlready(CorePick pick, {required bool wasRunning}) async {
    if (await _failure(pick, wasRunning: wasRunning) != null) return false;
    try {
      await _pick(pick);
      return true;
    } catch (e) {
      commonPrint.log('$pick not written: ${errorText(e)}');
      return false;
    }
  }

  Future<String?> _failure(CorePick pick, {required bool wasRunning}) async {
    try {
      return await failureOf(pick, wasRunning: wasRunning);
    } catch (e) {
      return errorText(e);
    }
  }

  /// The core to come back to: the one that runs, which is not the one picked
  /// when that did not load; the one picked while none runs.
  @visibleForTesting
  Future<CorePick> inUse() async {
    if (ref.read(coreStatusProvider) == CoreStatus.connected) {
      final running = await LibraryPlugin.instance.runningCore();
      // By what is mapped: a selected copy may have loaded and stayed unused.
      switch (running?.source) {
        case RunningCoreSource.bundled:
          return CorePick(running!.label);
        case RunningCoreSource.selected:
          return CorePick(running!.label, running.selectedDir);
        case RunningCoreSource.unknown || null:
      }
    }
    return selected();
  }

  @visibleForTesting
  Future<CorePick> selected() async {
    final label = await LibraryPlugin.instance.selectedEngine();
    return CorePick(label, (await LibraryPlugin.instance.activeDirs())[label]);
  }

  // Written with the failures of an earlier pick forgotten.
  Future<void> _pick(CorePick pick) async {
    final plugin = LibraryPlugin.instance;
    if (pick.dir case final dir?) {
      await plugin.setActive(pick.label, dir);
    } else {
      await plugin.clearActive(pick.label);
    }
    await plugin.setSelectedEngine(pick.label);
  }

  @visibleForTesting
  Future<void> recycle({required bool wasRunning}) => recycleRemote(
    // Not when the person or the network rules have it off by now.
    wasRunning: wasRunning && ref.read(runControllerProvider).wantsOn,
    recycle: ref.read(runControllerProvider).coreRecycle,
    keepsWish: true,
  );

  /// Why [pick] is not what runs now; null when it is, and the tunnel with it
  /// if it ran and is still wanted.
  @visibleForTesting
  Future<String?> failureOf(CorePick pick, {required bool wasRunning}) async {
    if (ref.read(coreStatusProvider) != CoreStatus.connected) {
      return ref.read(coreFailureProvider) ??
          appLocalizations.coreServiceDisconnected;
    }
    ref.invalidate(runningCoreProvider);
    final running = await ref.read(runningCoreProvider.future);
    if (running == null) return appLocalizations.libRunningUnknown;
    final source = pick.dir == null
        ? RunningCoreSource.bundled
        : RunningCoreSource.selected;
    if (running.label != pick.label ||
        running.selectedDir != pick.dir ||
        running.source != source) {
      return running.loadFailure?.reason ??
          appLocalizations.libNotAttached('$pick');
    }
    // The profile ran with the core before: refused, it is this core's doing,
    // whether or not the tunnel is wanted at the moment.
    if (wasRunning) {
      final refused = ref.read(profileApplyResultProvider)?.failure;
      if (refused != null) return refused;
    }
    if (wasRunning &&
        !ref.read(isStartProvider) &&
        ref.read(runControllerProvider).wantsOn) {
      return ref.read(coreFailureProvider) ??
          appLocalizations.setEngineNoTunnel;
    }
    return null;
  }

  /// Makes the engine that runs in place of the picked one the picked one.
  Future<void> keepRunning(RunningCore running) async {
    await LibraryPlugin.instance.setSelectedEngine(running.label);
    if (running.replaces case final failed?) {
      await LibraryPlugin.instance.clearLoadFailure(failed);
    }
    ref.invalidate(selectedEngineProvider);
    ref.invalidate(runningCoreProvider);
  }

  Future<void> dismissLoadFailure(String label) async {
    await LibraryPlugin.instance.clearLoadFailure(label);
    ref.invalidate(runningCoreProvider);
  }

  Future<void> delete(InstalledLibrary lib) async {
    // Still the pick of an engine that is not in use.
    final active = await LibraryPlugin.instance.activeDirs();
    if (active[lib.label] == lib.dir) {
      await LibraryPlugin.instance.clearActive(lib.label);
      ref.invalidate(activeLibraryDirsProvider);
    }
    await LibraryPlugin.instance.deleteInstalled(lib.dir);
    ref.invalidate(installedLibrariesProvider);
  }
}
