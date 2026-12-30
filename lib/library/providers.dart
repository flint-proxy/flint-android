import 'package:flint/controllers/run_controller.dart';
import 'package:flint/common/common.dart';
import 'package:flint/enum/enum.dart';
import 'package:flint/library/library_plugin.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/releases_client.dart';
import 'package:flint/library/swap.dart';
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

  // Throws when the new :remote does not run the selected core, so the
  // picker reports it instead of showing the selection as done.
  Future<void> switchTo(
    InstalledLibrary lib, {
    required bool wasRunning,
  }) async {
    await applyLibrarySelection(
      label: lib.label,
      dir: lib.dir,
      wasRunning: wasRunning,
      recycle: ref.read(runControllerProvider).coreRecycle,
    );
    await gcInstalledLibraries(lib.label);
    ref.invalidate(installedLibrariesProvider);
    ref.invalidate(activeLibraryDirsProvider);
    ref.invalidate(runningCoreProvider);
    final running = await ref.read(runningCoreProvider.future);
    if (running?.source != RunningCoreSource.selected) {
      final failure = running?.loadFailure;
      throw failure != null
          ? '${appLocalizations.libLoadFailed(failure.version)}: ${failure.reason}'
          : appLocalizations.libNotAttached(libVersionFromDir(lib.dir));
    }
  }

  Future<void> resetToBundled(String label, {required bool wasRunning}) async {
    await applyLibrarySelection(
      label: label,
      dir: null,
      wasRunning: wasRunning,
      recycle: ref.read(runControllerProvider).coreRecycle,
    );
    ref.invalidate(activeLibraryDirsProvider);
    ref.invalidate(runningCoreProvider);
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

  /// Runs [label] from now on: the picked download, or the APK's own copy.
  /// When it does not load, the engine picked before stays picked, which
  /// :remote runs already, and the reason is thrown.
  Future<void> switchEngine(String label, {required bool wasRunning}) async {
    final plugin = LibraryPlugin.instance;
    final before = await plugin.selectedEngine();
    await plugin.clearLoadFailure(label);
    await plugin.setSelectedEngine(label);
    try {
      await recycleRemote(
        wasRunning: wasRunning,
        recycle: ref.read(runControllerProvider).coreRecycle,
      );
      ref.invalidate(runningCoreProvider);
      final running = await ref.read(runningCoreProvider.future);
      if (running != null && running.label != label) {
        final reason = running.loadFailure?.reason ?? '';
        await plugin.setSelectedEngine(before);
        await plugin.clearLoadFailure(label);
        ref.invalidate(runningCoreProvider);
        throw EngineDidNotStart(label, reason);
      }
    } finally {
      ref.invalidate(selectedEngineProvider);
      ref.invalidate(activeLibraryDirsProvider);
      ref.invalidate(installedLibrariesProvider);
    }
  }
}
