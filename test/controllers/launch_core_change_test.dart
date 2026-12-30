import 'dart:async';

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

/// Waits for [library] to settle the change. The restart it waits for reads and
/// writes files, which takes no fixed number of turns of the event loop.
Future<void> _settled(_Library library) async {
  while (library.settled.isEmpty) {
    await Future<void>.delayed(const Duration(milliseconds: 5));
  }
  await pumpEventQueue();
}

// An app that died while it changed the core under a running tunnel.
void main() {
  setUpHome();
  setUp(() async {
    SharedPreferences.setMockInitialValues({});
    await preferences.setCoreChange(null);
    await preferences.setTunnelToResume(false);
  });

  test('the next launch starts the tunnel, then settles the change', () async {
    await preferences.setCoreChange(_change.toJson());
    await preferences.setTunnelToResume(true);
    final library = _Library();
    final h = harness(
      overrides: [libraryControllerProvider.overrideWith(() => library)],
    );
    await h.controller.launch();
    expect(h.read(isStartProvider), isTrue);
    await _settled(library);

    expect(library.settled, [_change.next]);
    expect(calls.indexOf('service.start'), lessThan(calls.indexOf('settle')));
    final shown = h.read(engineSwitchProvider)!;
    expect(shown.busy, isFalse);
    expect(shown.error, isA<CoreDidNotStart>());
  });

  test('a core that did not come up at all leaves the wish', () async {
    await preferences.setCoreChange(_change.toJson());
    await preferences.setTunnelToResume(true);
    final library = _Library();
    final h = harness(
      overrides: [libraryControllerProvider.overrideWith(() => library)],
    );
    h.core.initThrows = StateError('geo');
    await h.controller.launch();
    expect(h.read(isStartProvider), isFalse);
    expect(h.run.wantsOn, isTrue);
    h.core.initThrows = null;
    await _settled(library);
    expect(library.settled, [_change.next]);
    expect(h.read(isStartProvider), isTrue);
  });

  test('a stop asked for before the app died is not undone', () async {
    await preferences.setCoreChange(_change.toJson());
    await preferences.setTunnelToResume(true);
    final before = harness();
    unawaited(before.run.want(false));
    await pumpEventQueue();

    final library = _Library();
    final h = harness(
      overrides: [libraryControllerProvider.overrideWith(() => library)],
    );
    await h.controller.launch();
    expect(calls, isNot(contains('service.start')));
    expect(h.run.wantsOn, isFalse);
    await _settled(library);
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

  test('a start by leave of the network rules needs it again', () async {
    for (final failed in [false, true]) {
      final h = harness(isInit: true);
      await h.controller.launch();
      var allowed = true;
      h.run.launchWish(stands: () => allowed);
      final lane = h.read(statusQueueProvider);
      if (failed) lane.failed(lane.wish!.seq);

      final recycle = h.run.coreRecycle;
      await recycle.stop();
      allowed = false;
      await recycle.restartCore(true);
      expect(h.read(isStartProvider), isFalse, reason: 'failed: $failed');
    }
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
