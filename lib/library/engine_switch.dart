import 'package:dio/dio.dart' show CancelToken, DioException;
import 'package:flint/common/common.dart';
import 'package:flint/library/library_plugin.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/providers.dart';
import 'package:flint/library/swap.dart';
import 'package:flint/providers/providers.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

enum EngineStep { downloading, installing, switching }

/// A change of engine under way, or how the last one failed.
class EngineSwitchState {
  final String label;
  final EngineStep? step; // null once it failed
  final int received;
  final int total;
  final Object? error;

  const EngineSwitchState({
    required this.label,
    this.step,
    this.received = 0,
    this.total = 0,
    this.error,
  });

  bool get busy => step != null;

  double? get progress => total > 0 ? received / total : null;
}

final engineSwitchProvider = NotifierProvider<EngineSwitch, EngineSwitchState?>(
  EngineSwitch.new,
);

/// Changes the engine, downloading it first when the phone has none. It
/// outlives the screen: the tunnel stays on the old engine until the new one
/// is installed, so there is nothing to wait for in front of it.
class EngineSwitch extends Notifier<EngineSwitchState?> {
  CancelToken? _cancel;

  @override
  EngineSwitchState? build() => null;

  /// Runs [label] from now on. With [download] that release is installed
  /// first, an update of the engine in use included.
  Future<void> use(String label, {LibraryRelease? download}) =>
      _change(label, () async {
        if (download != null) await _install(download);
        return _newest(label, download?.version);
      });

  /// Runs this version of a core from now on.
  Future<void> pick(CorePick pick) => _change(pick.label, () async => pick);

  /// Keeps the engine that runs in place of the one picked, as the pick.
  Future<void> stay(RunningCore running) async {
    if (state?.busy ?? false) return;
    state = EngineSwitchState(label: running.label, step: EngineStep.switching);
    try {
      await ref.read(libraryControllerProvider.notifier).keepRunning(running);
      state = null;
    } catch (e) {
      state = EngineSwitchState(label: running.label, error: e);
    }
  }

  /// Settles the change of core the app died in, if any. Called once the launch
  /// is over: a restart of the core waits for it.
  Future<void> resume() async {
    final change = CoreChange.fromJson(await preferences.getCoreChange());
    // The providers may be gone by the time either wait ends.
    if (change == null || !ref.mounted || (state?.busy ?? false)) return;
    final label = change.next.label;
    state = EngineSwitchState(label: label, step: EngineStep.switching);
    try {
      await ref
          .read(libraryControllerProvider.notifier)
          .settleInterrupted(change);
      if (ref.mounted) state = null;
    } catch (e) {
      commonPrint.log('engine $label, after a restart: ${errorText(e)}');
      if (ref.mounted) state = EngineSwitchState(label: label, error: e);
    }
  }

  Future<void> _change(String label, Future<CorePick> Function() find) async {
    if (state?.busy ?? false) return;
    try {
      state = EngineSwitchState(label: label, step: EngineStep.switching);
      final next = await find();
      state = EngineSwitchState(label: label, step: EngineStep.switching);
      // Read now: a download takes its time.
      await ref
          .read(libraryControllerProvider.notifier)
          .change(next, wasRunning: ref.read(isStartProvider));
      await gcInstalledLibraries(label);
      ref.invalidate(installedLibrariesProvider);
      state = null;
    } catch (e) {
      final canceled = _cancel?.isCancelled ?? false;
      if (!canceled) {
        commonPrint.log('engine $label: ${errorText(e)}');
      }
      state = canceled ? null : EngineSwitchState(label: label, error: e);
    } finally {
      _cancel = null;
    }
  }

  void cancelDownload() {
    if (state?.step == EngineStep.downloading) _cancel?.cancel();
  }

  void dismissError() {
    if (!(state?.busy ?? false)) state = null;
  }

  Future<void> _install(LibraryRelease release) async {
    final cancel = _cancel = CancelToken();
    void show(EngineStep step, [int received = 0, int total = 0]) {
      state = EngineSwitchState(
        label: release.label,
        step: step,
        received: received,
        total: total,
      );
    }

    show(EngineStep.downloading, 0, release.sizeBytes);
    var percent = 0;
    await ref
        .read(libraryControllerProvider.notifier)
        .downloadAndInstall(
          release,
          cancelToken: cancel,
          onProgress: (received, total) {
            final size = total > 0 ? total : release.sizeBytes;
            if (size <= 0) return;
            if (received >= size) return show(EngineStep.installing);
            final now = received * 100 ~/ size;
            if (now == percent) return;
            percent = now;
            show(EngineStep.downloading, received, size);
          },
        );
  }

  // The version of an engine to run: the one just downloaded, the one picked
  // before, the copy in the APK, else the newest there is that fits this app.
  Future<CorePick> _newest(String label, String? version) async {
    final plugin = LibraryPlugin.instance;
    if (version == null) {
      final active = (await plugin.activeDirs())[label];
      if (active != null) return CorePick(label, active);
      final bundled = (await plugin.bundledVersions())[label] ?? '';
      if (bundled.isNotEmpty) return CorePick(label);
    }
    final abi = (await plugin.expectedBridgeAbi())[label];
    final installed =
        (await plugin.listInstalled())
            .where((e) => e.label == label && e.fits(abi))
            .where((e) => version == null || e.version == version)
            .toList()
          ..sort((a, b) => compareLibraryVersions(b.version, a.version));
    return CorePick(label, installed.firstOrNull?.dir);
  }
}

/// The download did not finish because of the connection, not of the release.
bool isDownloadFailure(Object? error) => error is DioException;
