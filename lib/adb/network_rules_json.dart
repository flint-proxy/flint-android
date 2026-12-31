import 'package:flint/enum/enum.dart';
import 'package:flint/network_rules/model.dart';

// The network rules as adb writes and reads them. Profiles go by their ids as
// text, or by name on the way in: an id is past what JSON readers keep whole.

/// What `rules/set` was given; null for what it leaves as it is.
typedef NetworkRulesInput = ({
  bool? enabled,
  DefaultNetworkAction? defaultAction,
  List<NetworkRule>? rules,
});

Map<String, Object?> networkRuleToJson(NetworkRule rule) => {
  'id': rule.id,
  'name': rule.name,
  'when': [for (final c in rule.conditions) _conditionToJson(c)],
  'match': rule.matchMode.name,
  'vpn': rule.action.vpn.name,
  'profile': rule.action.profileId?.toString(),
  'enabled': rule.enabled,
};

Map<String, Object?> _conditionToJson(NetworkCondition condition) =>
    switch (condition) {
      ProfileIs(:final profileId) => {
        'kind': 'profile_is',
        'profile': '$profileId',
      },
      Not(:final inner) => {
        'kind': 'not',
        'condition': _conditionToJson(inner),
      },
      _ => condition.toJson(),
    };

/// Reads [json], naming what is wrong with it in a [FormatException]: a rule
/// half understood would connect on the wrong network. [profile] finds a
/// profile by its id or name.
NetworkRulesInput networkRulesFromJson(
  Object? json, {
  required int Function(String ref) profile,
}) {
  final map = _object(json, 'the input');
  _only(map, const {'enabled', 'default', 'rules'}, 'the input');
  final rules = map['rules'];
  if (rules != null && rules is! List) {
    throw const FormatException('rules is a list');
  }
  return (
    enabled: _bool(map, 'enabled'),
    defaultAction: _name(map, 'default', DefaultNetworkAction.values),
    rules: rules == null
        ? null
        : [
            for (final (i, rule) in (rules as List).indexed)
              _rule(rule, i, profile),
          ],
  );
}

NetworkRule _rule(Object? json, int index, int Function(String) profile) {
  final where = 'rule ${index + 1}';
  final map = _object(json, where);
  _only(map, const {
    'id',
    'name',
    'when',
    'match',
    'vpn',
    'profile',
    'enabled',
  }, where);
  final when = map['when'];
  if (when is! List || when.isEmpty) {
    throw FormatException('$where: when is a list of conditions');
  }
  final id = map['id'];
  if (id != null && id is! int) throw FormatException('$where: id is a number');
  final ref = _text(map, 'profile');
  return NetworkRule(
    id: id as int? ?? 0,
    name: _text(map, 'name'),
    conditions: [for (final c in when) _condition(c, where, profile)],
    matchMode:
        _name(map, 'match', NetworkMatchMode.values) ?? NetworkMatchMode.all,
    action: NetworkAction(
      vpn:
          _name(map, 'vpn', NetworkVpnMode.values) ??
          (throw FormatException('$where: vpn is turnOn, turnOff or leave')),
      profileId: ref == null ? null : profile(ref),
    ),
    priority: index,
    enabled: _bool(map, 'enabled') ?? true,
  );
}

NetworkCondition _condition(
  Object? json,
  String where,
  int Function(String) profile,
) {
  final map = _object(json, '$where: a condition');
  switch (map['kind']) {
    case 'wifi_named':
      _only(map, const {'kind', 'ssid', 'match'}, where);
      final ssid = _text(map, 'ssid');
      if (ssid == null || ssid.isEmpty) {
        throw FormatException('$where: wifi_named needs an ssid');
      }
      return WifiNamed(
        ssid,
        match: _name(map, 'match', WifiMatch.values) ?? WifiMatch.exact,
      );
    case 'profile_is':
      _only(map, const {'kind', 'profile'}, where);
      final ref = _text(map, 'profile');
      if (ref == null) {
        throw FormatException('$where: profile_is needs a profile');
      }
      return ProfileIs(profile(ref));
    case 'not':
      _only(map, const {'kind', 'condition'}, where);
      return Not(_condition(map['condition'], where, profile));
    case 'any_wifi' || 'any_cellular' || 'any_ethernet':
      _only(map, const {'kind'}, where);
      return NetworkCondition.fromJson(map);
    case final kind:
      throw FormatException('$where: no condition of the kind $kind');
  }
}

Map<String, Object?> _object(Object? json, String what) =>
    json is Map<String, Object?>
    ? json
    : throw FormatException('$what is a JSON object');

void _only(Map<String, Object?> map, Set<String> known, String where) {
  for (final key in map.keys) {
    if (!known.contains(key)) throw FormatException('$where: no field $key');
  }
}

bool? _bool(Map<String, Object?> map, String key) => switch (map[key]) {
  null => null,
  final bool value => value,
  _ => throw FormatException('$key is true or false'),
};

String? _text(Map<String, Object?> map, String key) => switch (map[key]) {
  null => null,
  final String value => value,
  _ => throw FormatException('$key is text'),
};

T? _name<T extends Enum>(Map<String, Object?> map, String key, List<T> values) {
  final name = _text(map, key);
  if (name == null) return null;
  for (final value in values) {
    if (value.name == name) return value;
  }
  throw FormatException(
    '$key is one of ${values.map((v) => v.name).join(', ')}',
  );
}
