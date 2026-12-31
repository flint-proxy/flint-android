import 'dart:convert';
import 'dart:io';

import 'package:drift/native.dart';
import 'package:flint/adb/commands.dart';
import 'package:flint/common/shown.dart';
import 'package:flint/controllers/run_controller.dart';
import 'package:flint/database/database.dart';
import 'package:flint/models/models.dart';
import 'package:flint/providers/database.dart';
import 'package:flint/providers/providers.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart' show AppLifecycleState;
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../controllers/controller_harness.dart';

typedef _Answer = Map<String, Object?>;

extension on Harness {
  Future<_Answer> adb(
    String command, [
    Map<String, String> params = const {},
    String? input,
  ]) async =>
      jsonDecode(await read(adbCommandsProvider).run(command, params, input))
          as _Answer;
}

String _code(_Answer answer) {
  expect(answer['ok'], isFalse, reason: '$answer');
  return (answer['error'] as _Answer)['code'] as String;
}

void main() {
  setUpHome();
  setUp(() {
    SharedPreferences.setMockInitialValues({});
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
          const MethodChannel('flutter.baseflow.com/permissions/methods'),
          (call) async => 1,
        );
  });

  // Past its launch, with a database of its own.
  Harness launched({bool isInit = true}) {
    final db = Database(NativeDatabase.memory());
    addTearDown(db.close);
    final h = harness(
      isInit: isInit,
      overrides: [databaseProvider.overrideWithValue(db)],
    );
    h.read(startupGateProvider).open();
    return h;
  }

  test('help names the commands there are, and no others', () {
    final help = File(
      'android/app/src/main/kotlin/io/github/oviron/flint/adb/AdbCommand.kt',
    ).readAsStringSync();
    final named = RegExp(
      '^    "([a-z/]+)" to AdbCommand',
      multiLine: true,
    ).allMatches(help).map((m) => m[1]!).toSet();
    final run = RegExp(
      "^    '([a-z/]+)' =>",
      multiLine: true,
    ).allMatches(File('lib/adb/commands.dart').readAsStringSync());
    expect(
      named.difference({'help', 'status', 'on', 'off'}),
      {for (final m in run) m[1]!}.difference({'ready', 'on', 'off'}),
    );
  });

  test('an app never set up says so instead of waiting', () async {
    final h = harness(settings: const AppSettingProps());
    expect(_code(await h.adb('profiles')), 'setup_required');
  });

  test('the profiles, without what connects them', () async {
    final h = launched();
    final answer = await h.adb('profiles');
    expect(answer['ok'], isTrue);
    expect(answer['result'], [
      {
        'id': '1',
        'name': 'First',
        'subscription': false,
        'selected': true,
        'updated': null,
      },
      {
        'id': '2',
        'name': 'Second',
        'subscription': false,
        'selected': false,
        'updated': null,
      },
    ]);
  });

  test('a profile is found by its name or its id', () async {
    final h = launched();
    expect(
      (await h.adb('profiles/select', {'profile': 'Second'}))['ok'],
      isTrue,
    );
    expect(h.transactions.acceptedProfileId, 2);
    expect((await h.adb('profiles/select', {'profile': '1'}))['ok'], isTrue);
    expect(h.transactions.acceptedProfileId, 1);
    expect(
      _code(await h.adb('profiles/select', {'profile': '3'})),
      'not_found',
    );
    expect(_code(await h.adb('profiles/select')), 'bad_request');
  });

  test('a profile the core refuses is told with why', () async {
    final h = launched();
    h.transactions.refuse[2] = 'proxy 0: unknown type';
    final answer = await h.adb('profiles/select', {'profile': 'Second'});
    expect(_code(answer), 'refused');
    expect('${answer['error']}', contains('unknown type'));
  });

  test('rules are set as a whole and keep the ids they name', () async {
    final h = launched();
    for (final profile in [first, second]) {
      await h.read(databaseProvider).profiles.put(profile.toCompanion());
    }
    final set = await h.adb('rules/set', const {}, '''
{"enabled":true,"rules":[
  {"name":"a","when":[{"kind":"any_wifi"}],"vpn":"turnOn","profile":"Second"},
  {"name":"b","when":[{"kind":"any_cellular"}],"vpn":"turnOff"}]}''');
    expect(set['ok'], isTrue, reason: '$set');
    final rules = (set['result'] as _Answer)['rules'] as List;
    final [a, b] = rules.cast<_Answer>();
    expect((a['name'], a['profile'], b['name']), ('a', '2', 'b'));

    final swapped = await h.adb(
      'rules/set',
      const {},
      jsonEncode({
        'rules': [b, a],
      }),
    );
    expect((swapped['result'] as _Answer)['rules'] as List, [b, a]);
    expect((swapped['result'] as _Answer)['enabled'], isTrue);

    expect(
      _code(await h.adb('rules/set', const {}, '{"rules":1}')),
      'bad_input',
    );
    expect(_code(await h.adb('rules/set', const {}, 'rules')), 'bad_input');
    expect(_code(await h.adb('rules/set')), 'no_input');
    // No service runs here to act on them.
    expect((swapped['result'] as _Answer).remove('acting'), isFalse);
    expect((await h.adb('rules'))['result'], swapped['result']);
  });

  test('turning on and off goes the way the button goes', () async {
    final h = launched();
    expect((await h.adb('on'))['ok'], isTrue);
    expect(h.read(isStartProvider), isTrue);
    expect((await h.adb('off'))['ok'], isTrue);
    expect(h.read(isStartProvider), isFalse);
  });

  group('an app started for adb', () {
    Harness unseen() => harness(
      settings: const AppSettingProps(
        disclaimerAccepted: true,
        crashReports: false,
        usageStats: false,
        autoRun: true,
      ),
      overrides: [appShownProvider.overrideWithBuild((_, _) => false)],
    );

    test('connects nothing by itself until it is opened', () async {
      final h = unseen();
      await h.controller.launch();
      expect(calls, isNot(contains('service.start')));

      h.read(appShownProvider.notifier).update(AppLifecycleState.resumed);
      await pumpEventQueue();
      expect(calls, contains('service.start'));
    });

    test('opened after it was turned on, it does not start again', () async {
      final h = unseen();
      await h.controller.launch();
      await h.run.want(true);
      final starts = calls.where((c) => c == 'service.start').length;
      h.read(appShownProvider.notifier).update(AppLifecycleState.resumed);
      await pumpEventQueue();
      expect(calls.where((c) => c == 'service.start').length, starts);
    });
  });
}
