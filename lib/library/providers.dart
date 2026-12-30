import 'package:flint/controllers/run_controller.dart';
import 'package:flint/common/common.dart';
import 'package:flint/enum/enum.dart';
import 'package:flint/library/library_plugin.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/releases_client.dart';
import 'package:flint/library/swap.dart';
import 'package:flint/providers/core_failure.dart';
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

/// The Concord this app offers to download; null in a build made without one.
final concordReleaseProvider = FutureProvider<LibraryRelease?>((ref) async {
  final pinned = await LibraryPlugin.instance.pinnedConcord();
  final abi = (await ref.watch(libraryExpectedAbiProvider.future))[kLibConcord];
  if (pinned.version.isEmpty || abi == null) return null;
  return LibraryRelease.concord(
    version: pinned.version,
    sha256: pinned.sha256,
    sizeBytes: pinned.sizeBytes,
    bridgeAbi: abi,
    deviceAbi: await ref.watch(libraryDeviceAbiProvider.future),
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
    final before = await picked();
    try {
      await _pick(next);
      await recycle(wasRunning: wasRunning);
      final reason = await failureOf(next, wasRunning: wasRunning);
      if (reason == null) return;
      commonPrint.log('$next did not start: $reason');
      await _pick(before);
      // Its stand-in may be the core before, with the tunnel up.
      if (await failureOf(before, wasRunning: wasRunning) != null) {
        await recycle(wasRunning: wasRunning);
      }
      throw CoreDidNotStart(
        next,
        reason,
        restored: await failureOf(before, wasRunning: wasRunning) == null,
      );
    } finally {
      ref.invalidate(selectedEngineProvider);
      ref.invalidate(activeLibraryDirsProvider);
      ref.invalidate(installedLibrariesProvider);
      ref.invalidate(runningCoreProvider);
    }
  }

  @visibleForTesting
  Future<CorePick> picked() async {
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
    wasRunning: wasRunning,
    recycle: ref.read(runControllerProvider).coreRecycle,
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
    if (running.label != pick.label || running.source != source) {
      return running.loadFailure?.reason ??
          appLocalizations.libNotAttached('$pick');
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
