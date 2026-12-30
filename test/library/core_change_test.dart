import 'dart:ui' show Locale;

import 'package:flint/common/constant.dart';
import 'package:flint/common/preferences.dart';
import 'package:flint/enum/enum.dart';
import 'package:flint/l10n/l10n.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/providers.dart';
import 'package:flint/providers/profile_refusal.dart';
import 'package:flint/providers/providers.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

const _concordA = CorePick(kLibConcord, '/libs/concord-v0.1.1-flint.1');
const _concordB = CorePick(kLibConcord, '/libs/concord-v0.1.1-flint.2');
const _mihomo = CorePick(kLibMihomo);

/// The phone: what is picked, and what a fresh :remote makes of it.
class _Phone extends LibraryController {
  CorePick pick;
  CorePick running;
  bool tunnel;
  int recycles = 0;

  /// Picks that do not load, so mihomo runs in their place.
  final Set<CorePick> broken;

  /// Picks that load, but the tunnel does not come up with them.
  final Set<CorePick> tunnelless;

  /// Picks after which the core's process does not answer at all.
  final Set<CorePick> silent;

  /// Picks whose restart throws.
  final Set<CorePick> throwing;

  _Phone(
    this.pick, {
    this.tunnel = true,
    this.broken = const {},
    this.tunnelless = const {},
    this.silent = const {},
    this.throwing = const {},
  }) : running = pick;

  /// The change on disk while the core restarts, as an app that dies then
  /// leaves it.
  CoreChange? onDisk;

  @override
  Future<CorePick> inUse() async => running;

  @override
  Future<CorePick> selected() async => pick;

  @override
  Future<void> recycle({required bool wasRunning}) async {
    recycles++;
    onDisk = CoreChange.fromJson(await preferences.getCoreChange());
    if (throwing.contains(pick)) {
      tunnel = false;
      throw StateError('no service');
    }
    running = broken.contains(pick) ? _mihomo : pick;
    tunnel =
        wasRunning && !tunnelless.contains(running) && !silent.contains(pick);
  }

  @override
  Future<String?> failureOf(CorePick pick, {required bool wasRunning}) async {
    if (silent.contains(this.pick) && running == this.pick) return 'silent';
    if (running != pick) return 'not running';
    return wasRunning && !tunnel ? 'no tunnel' : null;
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const channel = MethodChannel('$packageName/library');

  setUpAll(() async {
    SharedPreferences.setMockInitialValues({});
    await AppLocalizations.load(const Locale('en'));
  });
  setUp(() => preferences.setCoreChange(null));

  Future<_Phone> phone(_Phone phone) async {
    final dirs = <String, String?>{phone.pick.label: phone.pick.dir};
    var label = phone.pick.label;
    messenger.setMockMethodCallHandler(channel, (call) async {
      final args = (call.arguments as Map?) ?? const {};
      switch (call.method) {
        case 'selectedEngine':
          return label;
        case 'activeDirs':
          return dirs;
        case 'setActive':
          dirs[args['label'] as String] = args['dir'] as String;
        case 'clearActive':
          dirs.remove(args['label']);
        case 'setSelectedEngine':
          label = args['label'] as String;
          phone.pick = CorePick(label, dirs[label]);
      }
      return null;
    });
    final container = ProviderContainer(
      overrides: [libraryControllerProvider.overrideWith(() => phone)],
    );
    addTearDown(() {
      container.dispose();
      messenger.setMockMethodCallHandler(channel, null);
    });
    return container.read(libraryControllerProvider.notifier) as _Phone;
  }

  Matcher didNotStart({required bool restored}) => throwsA(
    isA<CoreDidNotStart>().having((e) => e.restored, 'restored', restored),
  );

  test('a core that runs with the tunnel stays picked', () async {
    final p = await phone(_Phone(_mihomo));
    await p.change(_concordA, wasRunning: true);
    expect((p.pick, p.running, p.tunnel), (_concordA, _concordA, true));
    expect(p.recycles, 1);
  });

  test('Concord that does not load leaves mihomo picked and running', () async {
    final p = await phone(_Phone(_mihomo, broken: {_concordA}));
    await expectLater(
      p.change(_concordA, wasRunning: true),
      didNotStart(restored: true),
    );
    expect((p.pick, p.running, p.tunnel), (_mihomo, _mihomo, true));
    expect(p.recycles, 1, reason: 'mihomo already runs in its place');
  });

  test('a broken update brings back the version before it', () async {
    final p = await phone(_Phone(_concordA, broken: {_concordB}));
    await expectLater(
      p.change(_concordB, wasRunning: true),
      didNotStart(restored: true),
    );
    expect((p.pick, p.running, p.tunnel), (_concordA, _concordA, true));
    expect(p.recycles, 2);
  });

  test('a core the profile does not come up with is taken back', () async {
    final p = await phone(_Phone(_mihomo, tunnelless: {_concordA}));
    await expectLater(
      p.change(_concordA, wasRunning: true),
      didNotStart(restored: true),
    );
    expect((p.pick, p.running, p.tunnel), (_mihomo, _mihomo, true));
  });

  test('a core process that does not answer is a failure too', () async {
    final p = await phone(_Phone(_mihomo, silent: {_concordA}));
    await expectLater(
      p.change(_concordA, wasRunning: true),
      didNotStart(restored: true),
    );
    expect(p.pick, _mihomo);
  });

  test('a restart that throws is taken back like any other', () async {
    final p = await phone(_Phone(_mihomo, throwing: {_concordA}));
    p.running = _mihomo;
    await expectLater(
      p.change(_concordA, wasRunning: true),
      didNotStart(restored: true),
    );
    expect((p.pick, p.running, p.tunnel), (_mihomo, _mihomo, true));
  });

  test('comes back to the core that ran, not to a pick that failed', () async {
    // Concord was picked but did not load; mihomo has run since.
    const newer = CorePick(kLibMihomo, '/libs/mihomo-v2');
    final p = await phone(_Phone(_concordA, tunnelless: {newer}));
    p.running = _mihomo;
    await expectLater(
      p.change(newer, wasRunning: true),
      didNotStart(restored: true),
    );
    expect((p.pick, p.running), (_mihomo, _mihomo));
  });

  test('when nothing comes back, it says so', () async {
    final p = await phone(_Phone(_mihomo, tunnelless: {_concordA, _mihomo}));
    await expectLater(
      p.change(_concordA, wasRunning: true),
      didNotStart(restored: false),
    );
    expect(p.pick, _mihomo);
  });

  test('with the tunnel off, only the core counts', () async {
    final p = await phone(
      _Phone(_mihomo, tunnel: false, tunnelless: {_concordA}),
    );
    await p.change(_concordA, wasRunning: false);
    expect((p.pick, p.tunnel), (_concordA, false));
  });

  group('a change the app died in', () {
    const toMihomo = CoreChange(before: _concordA, next: _mihomo);

    // As the launch leaves it: [picked] runs, with the tunnel if it can.
    Future<_Phone> launched(
      CorePick picked, {
      Set<CorePick> tunnelless = const {},
      Set<CorePick> broken = const {},
    }) async {
      final p = await phone(
        _Phone(picked, tunnelless: tunnelless, broken: broken),
      );
      p.running = broken.contains(picked) ? _mihomo : picked;
      p.tunnel = !tunnelless.contains(p.running);
      return p;
    }

    test('is on disk while the core restarts, and gone after', () async {
      final p = await phone(_Phone(_concordA));
      await p.change(_mihomo, wasRunning: true);
      expect(p.onDisk!.before, _concordA);
      expect(p.onDisk!.next, _mihomo);
      expect(await preferences.getCoreChange(), isNull);
    });

    test('with the tunnel off there is nothing to settle', () async {
      await preferences.setCoreChange(toMihomo.toJson());
      final p = await phone(_Phone(_concordA, tunnel: false));
      await p.change(_mihomo, wasRunning: false);
      expect(p.onDisk, isNull);
      expect(await preferences.getCoreChange(), isNull);
    });

    test('stands when the new core came up at the launch', () async {
      final p = await launched(_mihomo);
      await preferences.setCoreChange(toMihomo.toJson());
      await p.settleInterrupted(toMihomo);
      expect((p.pick, p.tunnel, p.recycles), (_mihomo, true, 0));
      expect(await preferences.getCoreChange(), isNull);
    });

    test('is taken back when the new core refuses the profile', () async {
      final p = await launched(_mihomo, tunnelless: {_mihomo});
      await preferences.setCoreChange(toMihomo.toJson());
      await expectLater(
        p.settleInterrupted(toMihomo),
        didNotStart(restored: true),
      );
      expect((p.pick, p.running, p.tunnel), (_concordA, _concordA, true));
      expect(await preferences.getCoreChange(), isNull);
    });

    test('is taken back when mihomo runs in place of the new core', () async {
      final p = await launched(_concordA, broken: {_concordA});
      await expectLater(
        p.settleInterrupted(const CoreChange(before: _mihomo, next: _concordA)),
        didNotStart(restored: true),
      );
      expect((p.pick, p.tunnel, p.recycles), (_mihomo, true, 0));
    });

    test('that never got to its pick is no failure', () async {
      final p = await launched(_concordA);
      await p.settleInterrupted(toMihomo);
      expect((p.pick, p.tunnel, p.recycles), (_concordA, true, 0));
    });

    test('reads back as written; a broken record is none', () {
      final read = CoreChange.fromJson(toMihomo.toJson())!;
      expect((read.before, read.next), (_concordA, _mihomo));
      for (final json in [
        null,
        'x',
        <String, Object?>{},
        {'before': 1, 'next': 2},
        {
          'before': {'label': 'nope'},
          'next': {'label': kLibMihomo},
        },
      ]) {
        expect(CoreChange.fromJson(json), isNull);
      }
    });
  });

  group('failureOf', () {
    Future<String?> failure(
      CorePick pick,
      RunningCore? running, {
      CoreStatus status = CoreStatus.connected,
      void Function(StatusQueue lane)? wished,
      String? refused,
    }) {
      final container = ProviderContainer(
        overrides: [
          runningCoreProvider.overrideWith((_) async => running),
          coreStatusProvider.overrideWithBuild((_, _) => status),
          isStartProvider.overrideWithValue(false),
          if (refused != null)
            profileApplyResultProvider.overrideWithBuild(
              (_, _) => (
                profileId: 1,
                failure: refused,
                unanswered: false,
                noServers: false,
              ),
            ),
        ],
      );
      wished?.call(container.read(statusQueueProvider));
      addTearDown(container.dispose);
      return container
          .read(libraryControllerProvider.notifier)
          .failureOf(pick, wasRunning: wished != null);
    }

    test('the picked version runs', () async {
      expect(
        await failure(
          _concordA,
          RunningCore(
            label: kLibConcord,
            selectedDir: _concordA.dir,
            cores: const ['selected'],
          ),
        ),
        isNull,
      );
    });

    test('another engine runs, with the reason of the picked one', () async {
      expect(
        await failure(
          _concordA,
          const RunningCore(
            selectedDir: null,
            cores: ['bundled'],
            loadFailure: CoreLoadFailure(
              label: kLibConcord,
              dir: '',
              reason: 'dlopen failed',
            ),
          ),
        ),
        'dlopen failed',
      );
    });

    test('the copy of the APK runs instead of the picked version', () async {
      expect(
        await failure(
          const CorePick(kLibMihomo, '/libs/mihomo-v1'),
          const RunningCore(selectedDir: null, cores: ['bundled']),
        ),
        isNotNull,
      );
    });

    test('another version of the picked engine runs', () async {
      expect(
        await failure(
          _concordB,
          RunningCore(
            label: kLibConcord,
            selectedDir: _concordA.dir,
            cores: const ['selected'],
          ),
        ),
        isNotNull,
      );
    });

    test('a start that did not run is a failure, a stop is not', () async {
      const running = RunningCore(selectedDir: null, cores: ['bundled']);
      expect(
        await failure(
          _mihomo,
          running,
          wished: (lane) => lane.failed(lane.want(true).seq),
        ),
        isNotNull,
      );
      expect(
        await failure(
          _mihomo,
          running,
          wished: (lane) => lane.want(false, source: WishSource.coreChange),
        ),
        isNotNull,
        reason: 'the restart never came to its start',
      );
      expect(
        await failure(
          _mihomo,
          running,
          wished: (lane) => lane
            ..want(true)
            ..want(false),
        ),
        isNull,
      );
    });

    test('a refused profile counts with the tunnel kept off too', () async {
      expect(
        await failure(
          _mihomo,
          const RunningCore(selectedDir: null, cores: ['bundled']),
          refused: 'unsupported proxy',
          wished: (lane) => lane.want(false, source: WishSource.service),
        ),
        'unsupported proxy',
      );
    });

    test('no core connected, or none that says what it is', () async {
      expect(
        await failure(_mihomo, null, status: CoreStatus.disconnected),
        isNotNull,
      );
      expect(await failure(_mihomo, null), isNotNull);
    });
  });
}
