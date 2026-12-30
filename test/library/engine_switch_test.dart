import 'dart:async';

import 'package:dio/dio.dart';
import 'package:flint/common/constant.dart';
import 'package:flint/common/preferences.dart';
import 'package:flint/library/engine_switch.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/providers.dart';
import 'package:flint/providers/providers.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

final _release = LibraryRelease.concord(
  version: '0.1.1-flint.2',
  sha256: '00',
  sizeBytes: 1000,
  bridgeAbi: 1,
  deviceAbi: 'arm64-v8a',
);

class _Library extends LibraryController {
  final started = <CorePick>[];
  final download = Completer<void>();
  final settling = Completer<void>();
  final settled = Completer<void>();
  void Function(int, int)? progress;
  CancelToken? cancel;
  Object? startError;

  @override
  Future<void> fetchAndInstall(
    LibraryRelease rel, {
    void Function(int received, int total)? onProgress,
    CancelToken? cancelToken,
  }) {
    progress = onProgress;
    cancel = cancelToken;
    unawaited(
      cancelToken?.whenCancel.then((e) {
        if (!download.isCompleted) download.completeError(e);
      }),
    );
    return download.future;
  }

  @override
  Future<void> change(CorePick next, {required bool wasRunning}) async {
    started.add(next);
    if (startError case final error?) throw error;
  }

  @override
  Future<void> settleInterrupted(CoreChange change) {
    settling.complete();
    return settled.future;
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const channel = MethodChannel('$packageName/library');
  late _Library library;
  late ProviderContainer container;
  var bundled = <String, String>{};
  var picked = <String, String?>{};
  var installed = <String>[];

  setUp(() {
    bundled = {kLibMihomo: '1.19.36-flint.1'};
    picked = {};
    installed = [];
    messenger.setMockMethodCallHandler(channel, (call) async {
      switch (call.method) {
        case 'bundledVersions':
          return bundled;
        case 'activeDirs':
          return picked;
        case 'listInstalled':
          return [
            for (final version in installed)
              {
                'label': kLibConcord,
                'version': version,
                'dir': '/libs/concord-v$version',
                'sizeBytes': 1,
                'bridgeAbi': version.startsWith('9') ? 2 : 1,
              },
          ];
        case 'expectedBridgeAbi':
          return {kLibMihomo: 4, kLibConcord: 1};
      }
      return null;
    });
    library = _Library();
    container = ProviderContainer(
      overrides: [
        libraryControllerProvider.overrideWith(() => library),
        isStartProvider.overrideWithValue(false),
      ],
    );
  });

  tearDown(() {
    container.dispose();
    messenger.setMockMethodCallHandler(channel, null);
  });

  EngineSwitch engine() => container.read(engineSwitchProvider.notifier);
  EngineSwitchState? state() => container.read(engineSwitchProvider);

  test('downloads, picks the download and starts it', () async {
    final done = engine().use(kLibConcord, download: _release);
    await pumpEventQueue();
    expect(state()!.step, EngineStep.downloading);
    expect(state()!.total, 1000);

    library.progress!(420, 1000);
    expect(state()!.progress, 0.42);
    library.progress!(1000, 1000);
    expect(state()!.step, EngineStep.installing);

    installed = ['0.1.1-flint.1', '0.1.1-flint.2'];
    library.download.complete();
    await done;
    expect(library.started, [
      const CorePick(kLibConcord, '/libs/concord-v0.1.1-flint.2'),
    ]);
    expect(state(), isNull);
  });

  test('a canceled download changes nothing and is no failure', () async {
    final done = engine().use(kLibConcord, download: _release);
    await pumpEventQueue();
    engine().cancelDownload();
    await done;
    expect(library.cancel!.isCancelled, isTrue);
    expect(library.started, isEmpty);
    expect(state(), isNull);
  });

  test('a failed download keeps the engine and says so', () async {
    final done = engine().use(kLibConcord, download: _release);
    await pumpEventQueue();
    library.download.completeError(
      DioException(requestOptions: RequestOptions()),
    );
    await done;
    expect(library.started, isEmpty);
    expect(state()!.busy, isFalse);
    expect(isDownloadFailure(state()!.error), isTrue);
    engine().dismissError();
    expect(state(), isNull);
  });

  test('an engine that does not start is a failure of that engine', () async {
    installed = ['0.1.1-flint.1'];
    library.startError = const CoreDidNotStart(
      CorePick(kLibConcord),
      'bad ABI',
      restored: true,
    );
    await engine().use(kLibConcord);
    expect(state()!.label, kLibConcord);
    expect(state()!.error, isA<CoreDidNotStart>());
  });

  test('an installed engine without a pick runs its newest version', () async {
    // 9 was made for another version of the app.
    installed = ['0.1.1-flint.1', '0.1.1-flint.3', '9.0.0-flint.1'];
    await engine().use(kLibConcord);
    expect(library.started, [
      const CorePick(kLibConcord, '/libs/concord-v0.1.1-flint.3'),
    ]);
  });

  test('a pick made before is kept, and so is a bundled engine', () async {
    installed = ['0.1.1-flint.1', '0.1.1-flint.2'];
    picked = {kLibConcord: '/libs/concord-v0.1.1-flint.1'};
    await engine().use(kLibConcord);
    await engine().use(kLibMihomo);
    expect(library.started, [
      const CorePick(kLibConcord, '/libs/concord-v0.1.1-flint.1'),
      const CorePick(kLibMihomo),
    ]);
  });

  for (final fails in [false, true]) {
    test('a change settled after the providers are gone ends quietly, '
        'failed: $fails', () async {
      SharedPreferences.setMockInitialValues({});
      await preferences.setCoreChange(
        const CoreChange(
          before: CorePick(kLibConcord, '/libs/concord-v1'),
          next: CorePick(kLibMihomo),
        ).toJson(),
      );
      addTearDown(() => preferences.setCoreChange(null));
      final done = engine().resume();
      await library.settling.future;
      container.dispose();
      if (fails) {
        library.settled.completeError(StateError('refused'));
      } else {
        library.settled.complete();
      }
      await expectLater(done, completes);
    });
  }

  test('one change at a time', () async {
    final done = engine().use(kLibConcord, download: _release);
    await pumpEventQueue();
    await engine().use(kLibMihomo);
    expect(library.started, isEmpty);
    engine().cancelDownload();
    await done;
  });
}
