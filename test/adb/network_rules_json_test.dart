import 'dart:convert';

import 'package:flint/adb/network_rules_json.dart';
import 'package:flint/enum/enum.dart';
import 'package:flint/network_rules/model.dart';
import 'package:flutter_test/flutter_test.dart';

NetworkRulesInput _read(String json) => networkRulesFromJson(
  jsonDecode(json),
  profile: (ref) => switch (ref) {
    '396969792747081728' || 'Home' => 396969792747081728,
    _ => throw FormatException('no profile $ref'),
  },
);

void main() {
  test('what is left out is left as it is', () {
    expect(_read('{}'), (enabled: null, defaultAction: null, rules: null));
    expect(_read('{"enabled":false}').enabled, isFalse);
    expect(
      _read('{"default":"turnOff"}').defaultAction,
      DefaultNetworkAction.turnOff,
    );
    expect(_read('{"rules":[]}').rules, isEmpty);
  });

  test('rules keep their order and read back as they were written', () {
    final rules = _read('''
{"rules":[
  {"name":"Home","when":[{"kind":"wifi_named","ssid":"Home","match":"prefix"}],"vpn":"turnOn","profile":"Home"},
  {"when":[{"kind":"any_cellular"},{"kind":"not","condition":{"kind":"profile_is","profile":"Home"}}],
   "match":"any","vpn":"leave","enabled":false}
]}''').rules!;
    expect(rules, [
      const NetworkRule(
        name: 'Home',
        conditions: [WifiNamed('Home', match: WifiMatch.prefix)],
        action: NetworkAction(
          vpn: NetworkVpnMode.turnOn,
          profileId: 396969792747081728,
        ),
        priority: 0,
      ),
      const NetworkRule(
        conditions: [AnyCellular(), Not(ProfileIs(396969792747081728))],
        matchMode: NetworkMatchMode.any,
        action: NetworkAction(vpn: NetworkVpnMode.leave),
        priority: 1,
        enabled: false,
      ),
    ]);
    // An id is text: as a number it would not survive a reader of doubles.
    final written = jsonEncode({
      'rules': [for (final rule in rules) networkRuleToJson(rule)],
    });
    expect(written, contains('"396969792747081728"'));
    expect(_read(written).rules, rules);
  });

  test('what is not understood is refused, not passed over', () {
    for (final (json, reason) in [
      ('[]', 'JSON object'),
      ('{"rule":[]}', 'no field rule'),
      ('{"rules":{}}', 'a list'),
      ('{"enabled":"yes"}', 'true or false'),
      ('{"default":"off"}', 'turnOn, turnOff, leaveAsIs'),
      ('{"rules":[{"vpn":"turnOn"}]}', 'when'),
      ('{"rules":[{"when":[],"vpn":"turnOn"}]}', 'when'),
      ('{"rules":[{"when":[{"kind":"any_wifi"}]}]}', 'vpn'),
      ('{"rules":[{"when":[{"kind":"any_wfi"}],"vpn":"turnOn"}]}', 'any_wfi'),
      ('{"rules":[{"when":[{"kind":"wifi_named"}],"vpn":"turnOn"}]}', 'ssid'),
      (
        '{"rules":[{"when":[{"kind":"any_wifi"}],"vpn":"turnOn","profile":"X"}]}',
        'no profile X',
      ),
    ]) {
      expect(
        () => _read(json),
        throwsA(
          isA<FormatException>().having(
            (e) => e.message,
            'why',
            contains(reason),
          ),
        ),
        reason: json,
      );
    }
  });
}
