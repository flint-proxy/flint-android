import 'package:flint/common/common.dart';
import 'package:flint/controllers/run_controller.dart';
import 'package:flint/library/engine_switch.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/providers.dart';
import 'package:flint/providers/providers.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'controller_harness.dart';

const _change = CoreChange(
  before: CorePick(kLibConcord, '/libs/concord-v1'),
  next: CorePick(kLibMihomo),
);

// Restarts the core as a rollback does, which waits for the launch to end.
class _Library extends LibraryController {
  final settled = <CorePick>[];

  @override
  Future<void> settleInterrupted(CoreChange change) async {
    calls.add('settle');
    await ref.read(runControllerProvider).restartCore(true);
    settled.add(change.next);
    throw CoreDidNotStart(change.next, 'refused', restored: true);
  }
}

// An app that died while it changed the core under a running tunnel.
void main() {
  setUpHome();
  setUp(() async {
    SharedPreferences.setMockInitialValues({});
    await preferences.setCoreChange(null);
  });

  test('the next launch starts the tunnel, then settles the change', () async {
    await preferences.setCoreChange(_change.toJson());
    final library = _Library();
    final h = harness(
      overrides: [libraryControllerProvider.overrideWith(() => library)],
    );
    await h.controller.launch();
    expect(h.read(isStartProvider), isTrue);
    await pumpEventQueue(times: 200);

    expect(library.settled, [_change.next]);
    expect(calls.indexOf('service.start'), lessThan(calls.indexOf('settle')));
    final shown = h.read(engineSwitchProvider)!;
    expect(shown.busy, isFalse);
    expect(shown.error, isA<CoreDidNotStart>());
  });

  test('a stop while the core is replaced stands', () async {
    final h = harness(isInit: true);
    await h.controller.launch();
    await h.run.want(true);
    expect(h.read(isStartProvider), isTrue);

    final recycle = h.run.coreRecycle;
    await recycle.stop();
    expect(h.run.wantsOn, isTrue);
    await h.run.want(false);
    await recycle.restartCore(true);
    expect(h.read(isStartProvider), isFalse);

    // With no such stop the tunnel comes back.
    await h.run.want(true);
    await recycle.stop();
    await recycle.restartCore(true);
    expect(h.read(isStartProvider), isTrue);
  });

  test('without one nothing starts by itself', () async {
    final library = _Library();
    final h = harness(
      overrides: [libraryControllerProvider.overrideWith(() => library)],
    );
    await h.controller.launch();
    await pumpEventQueue(times: 200);
    expect(calls, isNot(contains('settle')));
    expect(h.read(isStartProvider), isFalse);
  });
}
