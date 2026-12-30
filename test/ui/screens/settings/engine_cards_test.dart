import 'package:flint/library/engine_switch.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/providers.dart';
import 'package:flint/providers/providers.dart';
import 'package:flint/ui/screens/settings/core.dart';
import 'package:flint/ui/screens/settings/engine_cards.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:riverpod_annotation/riverpod_annotation.dart' show Override;

import 'settings_host.dart';

class _Switch extends EngineSwitch {
  final EngineSwitchState? initial;
  final used = <(String, String?)>[];

  _Switch([this.initial]);

  @override
  EngineSwitchState? build() => initial;

  @override
  Future<void> use(String label, {LibraryRelease? download}) async =>
      used.add((label, download?.version));
}

Map<Object, Override> _engine(
  _Switch change, {
  String selected = kLibMihomo,
  Map<String, String?> active = const {},
  RunningCore? running,
}) => {
  engineSwitchProvider: engineSwitchProvider.overrideWith(() => change),
  selectedEngineProvider: selectedEngineProvider.overrideWith(
    (_) async => selected,
  ),
  activeLibraryDirsProvider: activeLibraryDirsProvider.overrideWith(
    (_) async => active,
  ),
  runningCoreProvider: runningCoreProvider.overrideWith((_) async => running),
};

void main() {
  group('engineOffer', () {
    LibraryRelease release(String version) => LibraryRelease.concord(
      version: version,
      sha256: '',
      sizeBytes: 1,
      bridgeAbi: 1,
      deviceAbi: 'arm64-v8a',
    );

    test('downloads an engine the phone does not have', () {
      expect(
        engineOffer(
          selected: false,
          current: null,
          release: release('0.1.1-flint.1'),
        ),
        EngineOffer.download,
      );
      expect(
        engineOffer(selected: false, current: null, release: null),
        EngineOffer.none,
      );
    });

    test('updates to the version of the app, never back', () {
      expect(
        engineOffer(
          selected: true,
          current: '0.1.1-flint.1',
          release: release('0.1.1-flint.2'),
        ),
        EngineOffer.update,
      );
      expect(
        engineOffer(
          selected: true,
          current: '0.1.1-flint.3',
          release: release('0.1.1-flint.2'),
        ),
        EngineOffer.none,
      );
    });
  });

  testWidgets('Concord is offered as a download, after a word about it', (
    tester,
  ) async {
    final change = _Switch();
    await pumpSettings(tester, const CoreView(), overrides: _engine(change));
    expect(find.text('Takes less memory'), findsOneWidget);
    await tester.tap(find.textContaining('Download and switch'));
    await tester.pumpAndSettle();
    expect(find.text('Switch to Concord?'), findsOneWidget);
    expect(change.used, isEmpty);
    await tester.tap(find.text('Use'));
    await tester.pumpAndSettle();
    expect(change.used, [(kLibConcord, '0.1.1-flint.1')]);
  });

  testWidgets('with the tunnel off, back to mihomo is one tap', (tester) async {
    final change = _Switch();
    await pumpSettings(
      tester,
      const CoreView(),
      overrides: _engine(
        change,
        selected: kLibConcord,
        active: const {kLibConcord: '/libs/concord-v0.1.1-flint.1'},
      ),
    );
    await tester.tap(find.text('Switch to mihomo'));
    await tester.pumpAndSettle();
    expect(change.used, [(kLibMihomo, null)]);
  });

  testWidgets('with the tunnel on, it asks first', (tester) async {
    final change = _Switch();
    await pumpSettings(
      tester,
      const CoreView(),
      overrides: {
        ..._engine(
          change,
          selected: kLibConcord,
          active: const {kLibConcord: '/libs/concord-v0.1.1-flint.1'},
        ),
        isStartProvider: isStartProvider.overrideWithValue(true),
      },
    );
    await tester.tap(find.text('Switch to mihomo'));
    await tester.pumpAndSettle();
    expect(change.used, isEmpty);
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(change.used, isEmpty);
  });

  testWidgets('a failure says what runs now, and offers it again', (
    tester,
  ) async {
    final change = _Switch(
      const EngineSwitchState(
        label: kLibConcord,
        error: CoreDidNotStart(
          CorePick(kLibConcord),
          'dlopen failed',
          restored: true,
        ),
      ),
    );
    await pumpSettings(tester, const CoreView(), overrides: _engine(change));
    expect(
      find.textContaining("Concord didn't start", findRichText: true),
      findsOneWidget,
    );
    expect(
      find.textContaining(
        'The core you had is running again.',
        findRichText: true,
      ),
      findsOneWidget,
    );
    expect(
      find.textContaining('dlopen failed', findRichText: true),
      findsOneWidget,
    );
    expect(find.textContaining('Download and switch'), findsOneWidget);
  });

  testWidgets('servers the engine left out are named', (tester) async {
    await pumpSettings(
      tester,
      const CoreView(),
      overrides: _engine(
        _Switch(),
        selected: kLibConcord,
        active: const {kLibConcord: '/libs/concord-v0.1.1-flint.1'},
        running: const RunningCore(
          label: kLibConcord,
          selectedDir: '/libs/concord-v0.1.1-flint.1',
          cores: ['selected'],
          skippedNodes: ['nl-1', 'de-2'],
        ),
      ),
    );
    expect(find.text('Skipped as not supported: nl-1, de-2'), findsOneWidget);
  });

  for (final scale in const [1.0, 2.0]) {
    testWidgets('the download fits 360 dp in Russian, text x$scale', (
      tester,
    ) async {
      await pumpSettings(
        tester,
        const SingleChildScrollView(child: Material(child: EngineCards())),
        locale: const Locale('ru'),
        size: const Size(360, 1600),
        textScale: scale,
        overrides: _engine(
          _Switch(
            const EngineSwitchState(
              label: kLibConcord,
              step: EngineStep.downloading,
              received: 26000000,
              total: 63000000,
            ),
          ),
        ),
      );
      expect(find.textContaining('Скачиваю…'), findsOneWidget);
      expect(find.text('Отмена'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });
  }
}
