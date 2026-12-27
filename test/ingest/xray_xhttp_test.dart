import 'dart:convert';

import 'package:flint/common/share_link.dart';
import 'package:flint/ingest/normalize.dart';
import 'package:flint/ingest/xray.dart';
import 'package:flutter_test/flutter_test.dart';

// Xray JSON and the share link of the same XHTTP settings are one reading
// (`xhttpOpts`): the same node, or the same refusal.

const _link =
    'vless://00000000-0000-4000-8000-000000000001@c.example:443'
    '?type=xhttp&security=reality&pbk=K&sni=c.example&path=%2Fx';

String _xray(Map<String, dynamic> xhttpSettings, {String remark = 'r'}) =>
    jsonEncode([
      {
        'remarks': remark,
        'outbounds': [
          {
            'protocol': 'vless',
            'settings': {
              'vnext': [
                {
                  'address': 'c.example',
                  'port': 443,
                  'users': [
                    {'id': '00000000-0000-4000-8000-000000000001'},
                  ],
                },
              ],
            },
            'streamSettings': {
              'network': 'xhttp',
              'security': 'reality',
              'realitySettings': {'publicKey': 'K', 'serverName': 'c.example'},
              'xhttpSettings': xhttpSettings,
            },
          },
        ],
      },
    ]);

Map<String, dynamic> _fromLink(Map<String, dynamic> extra, {String top = ''}) {
  final e = Uri.encodeQueryComponent(jsonEncode(extra));
  return parseShareLink('$_link$top&extra=$e#x')!['xhttp-opts']
      as Map<String, dynamic>;
}

Map<String, dynamic> _fromJson(Map<String, dynamic> xhttpSettings) =>
    parseXrayJson(_xray(xhttpSettings)).single['xhttp-opts']
        as Map<String, dynamic>;

// The reason an Xray JSON with [xhttpSettings] is refused; fails when it is
// imported.
String _refused(Map<String, dynamic> xhttpSettings) {
  final n = normalize(_xray(xhttpSettings));
  expect(n.proxies, isEmpty);
  expect(n.skipped, 1);
  expect(n.refused, hasLength(1));
  return n.refused.single;
}

void main() {
  const extras = <String, Map<String, dynamic>>{
    'every key': {
      'xPaddingBytes': '100-1000',
      'xPaddingObfsMode': true,
      'xPaddingKey': 'k',
      'xPaddingHeader': 'X-P',
      'xPaddingPlacement': 'header',
      'xPaddingMethod': 'tokenish',
      'uplinkHTTPMethod': 'PUT',
      'uplinkDataPlacement': 'body',
      'uplinkDataKey': 'd',
      'scMaxEachPostBytes': 1000000,
      'scMinPostsIntervalMs': '10-50',
      'noGRPCHeader': true,
      'xmux': {
        'maxConcurrency': '8-16',
        'hMaxRequestTimes': 100,
        'hKeepAlivePeriod': 15,
      },
    },
    'zeros are the defaults': {
      'xPaddingBytes': 0,
      'scMaxEachPostBytes': '0',
      'scMinPostsIntervalMs': '0-0',
      'xmux': {'maxConnections': 0, 'hKeepAlivePeriod': 0},
    },
    'padding only keeps the xmux defaults': {'xPaddingBytes': '100-1000'},
    'empty': <String, dynamic>{},
  };

  group('Xray JSON xhttpSettings match the share link', () {
    for (final MapEntry(key: name, value: extra) in extras.entries) {
      test('extra: $name', () {
        final link = _fromLink(extra, top: '&host=h.example&mode=packet-up');
        final json = _fromJson({
          'path': '/x',
          'host': 'h.example',
          'mode': 'packet-up',
          'extra': extra,
        });
        expect(json, link);
      });

      test('the same keys at the top of xhttpSettings: $name', () {
        expect(_fromJson({'path': '/x', ...extra}), _fromLink(extra));
      });
    }

    test('zeros never reach the core', () {
      final opts = _fromJson({
        'path': '/x',
        'xPaddingBytes': 0,
        'scMaxEachPostBytes': 0,
        'scMinPostsIntervalMs': '0-0',
      });
      expect(opts.keys, ['path', 'mode', 'reuse-settings']);
    });

    test('with extra, the other top keys are not read, as in Xray', () {
      expect(
        _fromJson({
          'path': '/x',
          'scMaxEachPostBytes': 0,
          'extra': {'xPaddingBytes': '100-1000'},
        }),
        _fromLink({'xPaddingBytes': '100-1000'}),
      );
    });

    test('a null extra reads as an empty one', () {
      expect(
        _fromJson({'path': '/x', 'xPaddingBytes': 'junk', 'extra': null}),
        _fromLink({}),
      );
    });

    test('top path, host and mode outrank extra\'s, as in Xray', () {
      expect(
        _fromJson({
          'path': '/x',
          'host': 'a.example',
          'extra': {'host': 'b.example', 'mode': 'packet-up', 'path': '/y'},
        }),
        _fromLink({}, top: '&host=a.example'),
      );
    });

    test('reuseSettings inside extra is xmux too', () {
      const xmux = {'maxConcurrency': '10-20'};
      expect(
        _fromJson({
          'path': '/x',
          'extra': {'reuseSettings': xmux},
        }),
        _fromLink({'xmux': xmux}),
      );
    });

    test('reuseSettings is the older spelling of xmux', () {
      const xmux = {'maxConcurrency': '10-20', 'maxConnections': 5};
      expect(
        _fromJson({'path': '/x', 'reuseSettings': xmux}),
        _fromLink({'xmux': xmux}),
      );
    });
  });

  group('Xray JSON reads what a client config carries beyond a link', () {
    test('headers become xhttp-opts headers; an empty map is none', () {
      final opts = _fromJson({
        'path': '/x',
        'headers': {'User-Agent': 'ua', 'X-A': 'b'},
      });
      expect(opts['headers'], {'User-Agent': 'ua', 'X-A': 'b'});
      expect(
        _fromJson({
          'path': '/x',
          'extra': {'headers': <String, dynamic>{}},
        }),
        _fromLink({}),
      );
    });

    test('headers of anything but strings are refused', () {
      expect(
        _refused({
          'path': '/x',
          'extra': {
            'headers': {'X-A': 1},
          },
        }),
        'r: xhttpSettings.extra.headers: expected an object of strings',
      );
    });

    test('keys of the server side are dropped', () {
      const server = {
        'noSSEHeader': true,
        'scMaxBufferedPosts': 30,
        'scStreamUpServerSecs': '20-80',
        'serverMaxHeaderBytes': 8192,
      };
      expect(_fromJson({'path': '/x', ...server}), _fromLink({}));
      expect(_fromLink(server), _fromLink({}));
      expect(
        _fromJson({
          'path': '/x',
          'extra': {...server, 'xPaddingBytes': '100-1000'},
        }),
        _fromLink({'xPaddingBytes': '100-1000'}),
      );
    });

    test('{from, to} ranges read as from-to', () {
      expect(
        _fromJson({
          'path': '/x',
          'xPaddingBytes': {'from': 100, 'to': 1000},
          'scMaxEachPostBytes': {'from': 0, 'to': 0},
          'xmux': {
            'maxConcurrency': {'from': 16, 'to': 32},
            'hMaxReusableSecs': {'from': 1800, 'to': 3000},
          },
        }),
        _fromLink({
          'xPaddingBytes': '100-1000',
          'scMaxEachPostBytes': '0-0',
          'xmux': {'maxConcurrency': '16-32', 'hMaxReusableSecs': '1800-3000'},
        }),
      );
    });

    test('a range object running backwards or not of integers is refused', () {
      expect(
        _refused({
          'path': '/x',
          'xPaddingBytes': {'from': 1000, 'to': 100},
        }),
        'r: xhttpSettings.xPaddingBytes: '
        'expected a number or a range like 100-1000',
      );
      expect(
        _refused({
          'path': '/x',
          'xmux': {
            'maxConcurrency': {'from': 'a', 'to': 2},
          },
        }),
        'r: xhttpSettings.xmux.maxConcurrency: '
        'expected a number or a range like 100-1000',
      );
    });

    test('a share link still refuses them', () {
      for (final extra in [
        {
          'headers': {'X-A': 'b'},
        },
        {
          'xPaddingBytes': {'from': 1, 'to': 2},
        },
      ]) {
        final e = Uri.encodeQueryComponent(jsonEncode(extra));
        final (:proxy, :refusal) = readShareLink('$_link&extra=$e');
        expect(proxy, isNull, reason: '$extra');
        expect(refusal, isNotNull, reason: '$extra');
      }
    });
  });

  group('Xray JSON xhttpSettings refused with a reason', () {
    test('a key the core would lose', () {
      final reason = _refused({
        'path': '/x',
        'extra': {
          'other': 1,
          'xmux': <String, dynamic>{'x': 1},
        },
      });
      expect(
        reason,
        'r: xhttpSettings.extra: unsupported fields: other, xmux.x',
      );
    });

    test('a range the core reads otherwise', () {
      expect(
        _refused({'path': '/x', 'scMaxEachPostBytes': '1000-1'}),
        'r: xhttpSettings.scMaxEachPostBytes: '
        'expected a number or a range like 100-1000',
      );
    });

    test('a Host header, in any case, is refused as Xray does', () {
      for (final key in ['Host', 'host', 'HOST']) {
        expect(
          _refused({
            'path': '/x',
            'extra': {
              'headers': {key: 'h.example'},
            },
          }),
          'r: xhttpSettings.extra.headers: a Host header; '
          'Xray takes it from host',
        );
      }
    });

    test('reuseSettings beside xmux inside extra', () {
      expect(
        _refused({
          'path': '/x',
          'extra': {
            'reuseSettings': {'maxConcurrency': '1'},
            'xmux': {'maxConcurrency': '1'},
          },
        }),
        'r: xhttpSettings.extra.reuseSettings: contradicts xmux',
      );
    });

    test('a keep-alive past the core\'s bounds, the least int64 too', () {
      for (final n in [-9223372036854775808, 0x80000000]) {
        expect(
          _refused({
            'path': '/x',
            'xmux': {'hKeepAlivePeriod': n},
          }),
          'r: xhttpSettings.xmux.hKeepAlivePeriod: expected a whole number',
        );
      }
      // The shared reading bounds a link's alias the same way.
      final (:proxy, :refusal) = readShareLink(
        '$_link&keep_alive_period=-9223372036854775808',
      );
      expect(proxy, isNull);
      expect(refusal!.reason, contains('keep_alive_period'));
    });

    test('an extra that is not an object', () {
      expect(
        _refused({'path': '/x', 'extra': 'x'}),
        'r: xhttpSettings.extra: is not a JSON object',
      );
    });

    test('reuseSettings beside xmux', () {
      expect(
        _refused({
          'path': '/x',
          'reuseSettings': {'maxConcurrency': '1'},
          'xmux': {'maxConcurrency': '1'},
        }),
        'r: xhttpSettings.reuseSettings: contradicts xmux',
      );
    });

    test('a refused node leaves the others of the feed in', () {
      final good = jsonDecode(_xray({'path': '/x'}, remark: 'ok')) as List;
      final bad = jsonDecode(_xray({'path': '/x', 'headers': 1})) as List;
      final n = normalize(jsonEncode([...good, ...bad]));
      expect(n.proxies, hasLength(1));
      expect(n.groups!.single.remark, 'ok');
      expect(n.refused, [
        'r: xhttpSettings.headers: expected an object of strings',
      ]);
    });

    test('a single-config object reports its refusal too', () {
      final profile =
          (jsonDecode(_xray({'path': '/x', 'extra': 1})) as List).single as Map;
      final n = normalize(jsonEncode({'outbounds': profile['outbounds']}));
      expect(n.proxies, isEmpty);
      expect(n.refused, ['xhttpSettings.extra: is not a JSON object']);
    });
  });

  group('a separate download server', () {
    const pool = {
      'max-concurrency': '16-32',
      'max-connections': '0',
      'c-max-reuse-times': '0',
      'h-max-request-times': '600-900',
      'h-max-reusable-secs': '1800-3000',
      'h-keep-alive-period': 0,
    };
    const down = {
      'address': 'down.example',
      'port': 8443,
      'network': 'xhttp',
      'security': 'tls',
      'tlsSettings': {
        'serverName': 'cdn.example',
        'fingerprint': 'firefox',
        'alpn': ['h2'],
      },
      'xhttpSettings': {
        'path': '/d',
        'mode': 'auto',
        'extra': {
          'scMaxEachPostBytes': 1000,
          'headers': {'X-A': 'b'},
          'xmux': {'maxConnections': 2},
        },
      },
    };
    Map<String, dynamic> extra(Object? download) => {
      'path': '/x',
      'extra': {'xPaddingBytes': '200-300', 'downloadSettings': download},
    };

    test('is read from Xray JSON and a link alike', () {
      final opts = _fromJson(extra(down));
      expect(opts['download-settings'], {
        'server': 'down.example',
        'port': 8443,
        'path': '/d',
        'host': '',
        'headers': {'X-A': 'b'},
        'tls': true,
        'servername': 'cdn.example',
        'alpn': ['h2'],
        'client-fingerprint': 'firefox',
        'skip-cert-verify': false,
        'name-cert-verify': '',
        'reality-opts': {'public-key': ''},
        'reuse-settings': {'max-connections': '2'},
      });
      expect(opts['x-padding-bytes'], '200-300');
      expect(opts, isNot(contains('sc-max-each-post-bytes')));
      expect(opts, isNot(contains('headers')));
      expect(
        _fromLink({'xPaddingBytes': '200-300', 'downloadSettings': down}),
        opts,
      );
    });

    // The core fills what is left out from the upload, here over REALITY.
    test('without security takes nothing from the upload', () {
      final opts = _fromLink({
        'downloadSettings': {
          'address': 'down.example',
          'port': '80',
          'network': 'xhttp',
        },
      });
      expect(opts['download-settings'], {
        'server': 'down.example',
        'port': 80,
        'path': '/',
        'host': '',
        'headers': <String, dynamic>{},
        'tls': false,
        'servername': '',
        'alpn': <String>[],
        'client-fingerprint': '',
        'skip-cert-verify': false,
        'name-cert-verify': '',
        'reality-opts': {'public-key': ''},
        'reuse-settings': pool,
      });
    });

    test('over REALITY of its own', () {
      final download = {
        'address': 'down.example',
        'port': 443,
        'network': 'xhttp',
        'security': 'reality',
        'realitySettings': {
          'password': 'D',
          'shortId': 'ab',
          'serverName': 'cover.example',
          'spiderX': '/',
        },
      };
      Map<String, dynamic> read(Map<String, dynamic> opts) =>
          opts['download-settings'] as Map<String, dynamic>;
      final link = read(_fromLink({'downloadSettings': download}));
      expect(link['servername'], 'cover.example');
      expect(link['client-fingerprint'], 'chrome');
      expect(link['reality-opts'], containsPair('public-key', 'D'));
      expect(link['reality-opts'], containsPair('short-id', 'ab'));
      expect(read(_fromJson(extra(download)))['client-fingerprint'], 'random');
    });

    test('takes the random fingerprint where the feed does', () {
      final node = parseXrayJson(
        _xray(extra(down)),
        fingerprint: 'random',
      ).single;
      expect(
        (node['xhttp-opts'] as Map)['download-settings'],
        containsPair('client-fingerprint', 'random'),
      );
    });

    test('null is none', () {
      expect(_fromJson(extra(null)), isNot(contains('download-settings')));
    });

    test('is refused where the core would do otherwise', () {
      const at = 'r: xhttpSettings.extra.downloadSettings';
      const plain = {
        'address': 'down.example',
        'port': 443,
        'network': 'xhttp',
      };
      for (final (download, reason) in <(Object, String)>[
        (1, ': expected an object'),
        ({...plain}..remove('address'), '.address: is missing'),
        ({...plain, 'port': 0}, '.port: expected a port, got "0"'),
        ({...plain, 'network': 'ws'}, '.network: transport "ws"'),
        ({...plain, 'security': 'x'}, '.security: security "x"'),
        (
          {
            ...plain,
            'sockopt': {'mark': 1},
          },
          ': unsupported fields: sockopt',
        ),
        (
          {
            ...plain,
            'security': 'tls',
            'tlsSettings': {'echConfigList': 'A'},
          },
          '.tlsSettings: unsupported fields: echConfigList',
        ),
        (
          {...plain, 'security': 'reality'},
          '.realitySettings.publicKey: is missing',
        ),
        (
          {
            ...plain,
            'xhttpSettings': {
              'extra': {'xPaddingBytes': '1-2'},
            },
          },
          '.xhttpSettings: x-padding-bytes differs from the upload',
        ),
        (
          {
            ...plain,
            'xhttpSettings': {
              'extra': {'downloadSettings': plain},
            },
          },
          '.xhttpSettings.extra: unsupported fields: downloadSettings',
        ),
      ]) {
        expect(_refused(extra(download)), startsWith('$at$reason'));
      }
      expect(
        _refused({...extra(plain), 'mode': 'stream-one'}),
        '$at: cannot be used in the stream-one mode',
      );
    });
  });

  test('a code of servers all refused says why', () {
    final code = _xray({'path': '/x', 'extra': 1});
    expect(firstIngestable([code]), isNull);
    expect(firstRefused(['not a code', code]), [
      'r: xhttpSettings.extra: is not a JSON object',
    ]);
    expect(firstRefused(['not a code']), isEmpty);
  });
}
