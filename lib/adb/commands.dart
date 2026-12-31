import 'dart:async';
import 'dart:convert';

import 'package:collection/collection.dart';
import 'package:flint/adb/network_rules_json.dart';
import 'package:flint/common/common.dart';
import 'package:flint/controllers/config_updater.dart';
import 'package:flint/controllers/profile_applier.dart';
import 'package:flint/controllers/profile_write_controller.dart';
import 'package:flint/controllers/profiles_controller.dart';
import 'package:flint/controllers/proxies_controller.dart';
import 'package:flint/controllers/run_controller.dart';
import 'package:flint/core/core.dart';
import 'package:flint/enum/enum.dart';
import 'package:flint/manager/network_rules_bridge.dart';
import 'package:flint/models/models.dart';
import 'package:flint/providers/database.dart';
import 'package:flint/providers/location_permission.dart';
import 'package:flint/providers/network_rules_settings.dart';
import 'package:flint/providers/plugins.dart';
import 'package:flint/providers/profile_refusal.dart';
import 'package:flint/providers/providers.dart';
import 'package:flint/telemetry/telemetry.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

/// Why a command was not done: a [code] to tell it by, and words.
class AdbError implements Exception {
  final String code;
  final String message;

  const AdbError(this.code, this.message);

  @override
  String toString() => message;
}

final adbCommandsProvider = Provider<AdbCommands>(AdbCommands.new);

/// The commands of adb that are the app's: profiles, network rules, groups
/// and connections. Each goes the way the screen's own action goes, and
/// answers once it is done and kept. Android's side, with `help`, is
/// adb/AdbCommands.kt.
///
/// No answer carries a config, a server's address, a key or a subscription's
/// link.
class AdbCommands {
  final Ref _ref;

  AdbCommands(this._ref);

  // One command at a time: two agents take turns.
  final _lane = SerialQueue();

  ProfilesController get _profiles => _ref.read(profilesControllerProvider);

  ProxiesController get _proxies => _ref.read(proxiesControllerProvider);

  CoreController get _core => _ref.read(coreControllerProvider);

  /// Runs [command] and gives its answer as a line of JSON.
  Future<String> run(
    String command,
    Map<String, String> params,
    String? input,
  ) async {
    Map<String, Object?> error(String code, String message) => {
      'ok': false,
      'error': {'code': code, 'message': message},
    };
    Map<String, Object?> answer;
    try {
      await _started();
      final result = await _lane.run(() => _run(command, params, input));
      answer = {'ok': true, 'result': result};
    } on AdbError catch (e) {
      answer = error(e.code, e.message);
    } on ProfileImportError catch (e) {
      answer = error('refused', e.reason);
    } on FormatException catch (e) {
      answer = error('bad_input', e.message);
    } catch (e) {
      commonPrint.log(
        'adb $command: ${errorText(e)}',
        logLevel: LogLevel.warning,
      );
      answer = error('failed', errorText(e));
    }
    return jsonEncode(answer);
  }

  // The launch is over. One that waits for an answer only the person can give
  // does not end without a screen.
  Future<void> _started() async {
    final app = _ref.read(appSettingProvider);
    if (!app.disclaimerAccepted ||
        app.crashReports == null && await telemetry.available()) {
      throw const AdbError(
        'setup_required',
        'open Flint once and answer what it asks at the first start',
      );
    }
    await _ref.read(startupGateProvider).after(() async {});
  }

  Future<Object?> _run(
    String command,
    Map<String, String> params,
    String? input,
  ) => switch (command) {
    'ready' => Future.value(),
    'on' => _turn(on: true),
    'off' => _turn(on: false),
    'profiles' => _listProfiles(),
    'profiles/add' => _add(params, _needed(input)),
    'profiles/replace' => _replace(_profile(params), _needed(input)),
    'profiles/select' => _select(_profile(params)),
    'profiles/update' => _update(_profile(params)),
    'profiles/rename' => _rename(_profile(params), _param(params, 'name')),
    'profiles/remove' => _remove(_profile(params)),
    'rules' => _listRules(),
    'rules/set' => _setRules(_needed(input)),
    'groups' => _listGroups(),
    'groups/select' => _selectProxy(_param(params, 'group'), params['proxy']),
    'delay' => _delay(params['group'], params['proxy']),
    'connections' => _connections(int.tryParse(params['limit'] ?? '') ?? 50),
    'connections/close' => _closeConnections(params['id']),
    _ => throw AdbError('unknown_command', 'no command $command; see help'),
  };

  String _needed(String? input) => input != null && input.trim().isNotEmpty
      ? input
      : throw const AdbError(
          'no_input',
          'write the input first and name it with input=',
        );

  String _param(Map<String, String> params, String name) {
    final value = params[name];
    if (value == null || value.isEmpty) {
      throw AdbError('bad_request', 'the command needs $name');
    }
    return value;
  }

  Future<Object?> _turn({required bool on}) async {
    await _ref.read(runControllerProvider).want(on);
    return null;
  }

  // ---- Profiles

  Profile _profile(Map<String, String> params) =>
      _find(_param(params, 'profile'));

  Profile _find(String ref) {
    final profiles = _ref.read(profilesProvider);
    final byId = profiles.firstWhereOrNull((p) => '${p.id}' == ref);
    if (byId != null) return byId;
    final named = profiles.where((p) => p.realLabel == ref).toList();
    return switch (named) {
      [final one] => one,
      [] => throw AdbError('not_found', 'no profile $ref'),
      _ => throw AdbError('not_found', 'several profiles are named $ref'),
    };
  }

  Map<String, Object?> _describe(Profile profile) => {
    'id': '${profile.id}',
    'name': profile.realLabel,
    'subscription': profile.type == ProfileType.url,
    'selected': profile.id == _ref.read(currentProfileIdProvider),
    'updated': profile.lastUpdateDate?.toIso8601String(),
  };

  Future<Object?> _listProfiles() async => [
    for (final profile in _ref.read(profilesProvider)) _describe(profile),
  ];

  Future<Object?> _add(Map<String, String> params, String input) async {
    final imported = await _profiles.importProfileText(input);
    final name = params['name'] ?? '';
    final before = _ref.read(currentProfileIdProvider);
    _profiles.putProfile(
      name.isEmpty ? imported : imported.copyWith(label: name),
    );
    // The first one is chosen as it comes and is applied like any choice.
    if (params['select'] == '1' || before == null) {
      await _switchTo(imported.id);
    }
    await _kept();
    return _describe(_find('${imported.id}'));
  }

  Future<Object?> _replace(Profile profile, String input) async {
    final config = await _profiles.configFrom(input);
    final refusal = await _ref
        .read(profileWriteControllerProvider)
        .writeProfileText(profile.id, config);
    if (refusal != null) throw AdbError('refused', refusal);
    await _kept();
    return _describe(_find('${profile.id}'));
  }

  Future<Object?> _select(Profile profile) async {
    await _switchTo(profile.id);
    await _kept();
    return _describe(_find('${profile.id}'));
  }

  Future<void> _switchTo(int id) async {
    if (await _ref.read(profileApplierProvider).switchProfile(id)) return;
    final result = _ref.read(profileApplyResultProvider);
    throw AdbError(
      'refused',
      (result?.profileId == id ? result?.failure : null) ??
          'the core did not take the profile; the one before stays',
    );
  }

  Future<Object?> _update(Profile profile) async {
    if (profile.type != ProfileType.url) {
      throw const AdbError('bad_request', 'the profile is no subscription');
    }
    try {
      await _profiles.updateProfile(profile);
    } on String catch (refusal) {
      throw AdbError('refused', refusal);
    }
    await _kept();
    return _describe(_find('${profile.id}'));
  }

  Future<Object?> _rename(Profile profile, String name) async {
    _profiles.putProfile(profile.copyWith(label: name));
    await _kept();
    return _describe(_find('${profile.id}'));
  }

  Future<Object?> _remove(Profile profile) async {
    final selected = profile.id == _ref.read(currentProfileIdProvider);
    await _profiles.deleteProfile(profile.id);
    // The next one was chosen in its place.
    final next = _ref.read(currentProfileIdProvider);
    if (selected && next != null) await _switchTo(next);
    await _kept();
    return _listProfiles();
  }

  // On disk now rather than in a moment: with the command over, Android may
  // stop the process.
  Future<void> _kept() async {
    await _ref.read(profilesProvider.notifier).written;
    await preferences.whenConfigFree();
    if (!await preferences.saveConfig(_ref.read(configProvider))) {
      throw const AdbError('not_kept', 'done, but the settings were not saved');
    }
  }

  // ---- Network rules

  Future<Map<String, Object?>> _listRules() async {
    final settings = _ref.read(networkRulesSettingsProvider);
    final rules = await _ref
        .read(databaseProvider)
        .networkRulesDao
        .watchAll()
        .first;
    await _ref.read(locationPermissionProvider.notifier).refresh();
    return {
      'enabled': settings.enabled,
      'default': settings.defaultAction.name,
      // Without it no rule for a named Wi-Fi network matches.
      'location': _ref.read(locationPermissionProvider).name,
      'rules': [for (final rule in rules) networkRuleToJson(rule)],
    };
  }

  Future<Object?> _setRules(String input) async {
    final set = networkRulesFromJson(
      jsonDecode(input),
      profile: (ref) => _find(ref).id,
    );
    if (set.rules case final rules?) {
      await _ref.read(databaseProvider).networkRulesDao.replaceAll(rules);
    }
    final settings = _ref.read(networkRulesSettingsProvider.notifier);
    if (set.defaultAction case final action?) settings.setDefaultAction(action);
    if (set.enabled case final enabled?) settings.setEnabled(enabled);
    await _kept();
    // The service reads the rules from a file of its own.
    final acting = await _ref.read(networkRulesHandOverProvider).now();
    return {'acting': acting, ...await _listRules()};
  }

  // ---- Groups and connections

  Future<List<Group>> _groups() async =>
      await _proxies.updateGroups() ??
      (throw const AdbError('no_answer', 'the core did not answer'));

  Future<Object?> _listGroups() async => [
    for (final group in await _groups())
      {
        'name': group.name,
        'type': group.type.name,
        'now': group.now,
        'proxies': [for (final proxy in group.all) proxy.name],
      },
  ];

  Future<Object?> _selectProxy(String name, String? proxy) async {
    final group = await _group(name);
    final automatic = group.type.isComputedSelected;
    if (!automatic && group.type != GroupType.Selector) {
      throw AdbError('bad_request', 'nothing is picked in $name');
    }
    if (proxy == null && !automatic) {
      throw const AdbError('bad_request', 'the command needs proxy');
    }
    if (proxy != null && !group.all.any((p) => p.name == proxy)) {
      throw AdbError('not_found', 'no $proxy in $name');
    }
    final pick = proxy ?? '';
    _proxies.updateCurrentSelectedMap(name, pick);
    final refusal = await _proxies.changeProxy(
      groupName: name,
      proxyName: pick,
    );
    if (refusal.isNotEmpty) throw AdbError('refused', refusal);
    await _kept();
    // For the next start without the app, which runs what was accepted.
    await _ref.read(configUpdaterProvider).publishAcceptedSettings();
    return {'name': name, 'now': (await _group(name)).now};
  }

  Future<Group> _group(String name) async =>
      (await _groups()).getGroup(name) ??
      (throw AdbError('not_found', 'no group $name'));

  Future<Object?> _delay(String? groupName, String? proxy) async {
    final groups = await _groups();
    // A server is measured by the address its group is measured by.
    final group = groups.firstWhereOrNull(
      (g) =>
          (groupName == null || g.name == groupName) &&
          (proxy == null || g.all.any((p) => p.name == proxy)),
    );
    if (group == null) {
      throw AdbError(
        'not_found',
        'no ${[?proxy, if (groupName != null) 'group $groupName'].join(' in ')}',
      );
    }
    if (proxy == null) {
      await _proxies.testGroupsDelay([group]);
    } else {
      await _proxies.testProxyDelay(proxy, group.testUrl);
    }
    int? answered(String name) {
      final ms = _ref.read(
        getDelayProvider(proxyName: name, testUrl: group.testUrl),
      );
      return ms != null && ms > 0 ? ms : null;
    }

    return {
      for (final name in proxy == null ? group.all.map((p) => p.name) : [proxy])
        name: answered(name),
    };
  }

  Future<Object?> _connections(int limit) async {
    final open = (await _core.getConnections()).sortedBy((c) => c.start);
    return {
      'open': open.length,
      'connections': [
        for (final c in open.reversed.take(limit))
          {
            'id': c.id,
            'to': [
              c.metadata.host,
              c.metadata.destinationIP,
            ].firstWhere((s) => s.isNotEmpty, orElse: () => ''),
            'port': c.metadata.destinationPort,
            'network': c.metadata.network,
            'app': c.metadata.process,
            'rule': [
              c.rule,
              c.rulePayload,
            ].where((s) => s.isNotEmpty).join(','),
            'chain': c.chains.reversed.toList(),
            'up': c.upload,
            'down': c.download,
          },
      ],
    };
  }

  Future<Object?> _closeConnections(String? id) async {
    final closed = id == null
        ? await _core.closeAllConnections()
        : await _core.closeConnection(id);
    if (!closed) throw const AdbError('no_answer', 'the core closed nothing');
    return null;
  }
}
