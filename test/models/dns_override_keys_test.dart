import 'dart:convert';

import 'package:flint/enum/enum.dart';
import 'package:flint/models/models.dart';
import 'package:flutter_test/flutter_test.dart';

Map<String, Object?> _saved(ClashConfig config) =>
    jsonDecode(jsonEncode(config)) as Map<String, Object?>;

void main() {
  group('dnsOverrideKeys', () {
    test('a fresh config overrides no DNS key', () {
      expect(defaultClashConfig.dnsOverrideKeys, isEmpty);
    });

    test('a config without the key set overrides no DNS key', () {
      final saved = _saved(defaultClashConfig)..remove('dns-override-keys');

      final config = ClashConfig.fromJson(saved);

      expect(config.dnsOverrideKeys, isEmpty);
    });

    test('a saved key set survives a round trip', () {
      final saved = _saved(
        defaultClashConfig.copyWith(dnsOverrideKeys: {'ipv6', 'nameserver'}),
      );

      expect(ClashConfig.fromJson(saved).dnsOverrideKeys, {
        'ipv6',
        'nameserver',
      });
    });

    test('the DNS port is closed by default, a saved old default too', () {
      Map<String, Object?> saved(Set<String> keys) => _saved(
        defaultClashConfig.copyWith(
          dns: defaultDns.copyWith(listen: '0.0.0.0:1053', ipv6: true),
          dnsOverrideKeys: keys,
        ),
      );

      expect(defaultDns.listen, isEmpty);
      final config = ClashConfig.fromJson(saved({'ipv6'}));
      expect(config.dns.listen, isEmpty);
      expect(config.dns.ipv6, isTrue);
      expect(
        ClashConfig.fromJson(saved({'listen'})).dns.listen,
        '0.0.0.0:1053',
      );
    });

    test('editing DNS adds only the keys whose value changed', () {
      final config = defaultClashConfig
          .copyWith(dnsOverrideKeys: {'listen'})
          .withDns(
            defaultDns.copyWith(ipv6: true, enhancedMode: DnsMode.redirHost),
          );

      expect(config.dnsOverrideKeys, {'listen', 'ipv6', 'enhanced-mode'});
      expect(config.dns.ipv6, isTrue);
    });

    test('setting a key back to its default keeps it overridden', () {
      final config = defaultClashConfig
          .withDns(defaultDns.copyWith(ipv6: true))
          .withDns(defaultDns);

      expect(config.dnsOverrideKeys, {'ipv6'});
    });
  });
}
