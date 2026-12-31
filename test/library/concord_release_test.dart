import 'dart:convert';

import 'package:dio/dio.dart';
import 'package:flint/common/constant.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/providers.dart';
import 'package:flint/library/releases_client.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';

const _api =
    'https://api.github.com/repos/flint-proxy/libconcord-android/releases';

/// GitHub with the pages given; anything else is not found.
class _GitHub implements HttpClientAdapter {
  final Map<String, String> pages;
  final asked = <String>[];

  _GitHub(this.pages);

  @override
  Future<ResponseBody> fetch(
    RequestOptions options,
    Stream<Uint8List>? requestStream,
    Future<void>? cancelFuture,
  ) async {
    final url = '${options.uri}';
    asked.add(url);
    final page = pages[url];
    return ResponseBody.fromString(
      page ?? 'not found',
      page == null ? 404 : 200,
      headers: {
        Headers.contentTypeHeader: [
          url == _api ? Headers.jsonContentType : 'application/octet-stream',
        ],
      },
    );
  }

  @override
  void close({bool force = false}) {}
}

/// Releases of libconcord-android as GitHub answers, by version: the bridge
/// ABI of each and whether it is signed yet.
_GitHub _releases(Map<String, ({int bridgeAbi, bool signed})> releases) {
  String url(String version, String file) =>
      'https://github.com/flint-proxy/libconcord-android/releases/download/'
      'v$version/$file';
  return _GitHub({
    _api: jsonEncode([
      for (final MapEntry(key: version, value: r) in releases.entries)
        {
          'tag_name': 'v$version',
          'assets': [
            for (final suffix in [
              'aar',
              if (r.signed) ...['aar.asc', 'aar.sig'],
              'metadata.json',
            ])
              {
                'name': 'libconcord-android-v$version.$suffix',
                'size': 7,
                'browser_download_url': url(
                  version,
                  'libconcord-android-v$version.$suffix',
                ),
              },
          ],
        },
    ]),
    for (final MapEntry(key: version, value: r) in releases.entries)
      url(version, 'libconcord-android-v$version.metadata.json'): jsonEncode({
        'core': {'name': 'concord', 'version': 'v$version'},
        'bridgeABI': r.bridgeAbi,
        'abis': ['arm64-v8a', 'x86_64'],
        'sha256': 'sha-$version',
      }),
  });
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const channel = MethodChannel('$packageName/library');
  var bundled = <String, String>{};

  setUp(() {
    bundled = {kLibMihomo: '1.19.36-flint.5'};
    messenger.setMockMethodCallHandler(
      channel,
      (call) async => switch (call.method) {
        'expectedBridgeAbi' => {kLibMihomo: 4, kLibConcord: 1},
        'deviceAbi' => 'arm64-v8a',
        'bundledVersions' => bundled,
        'pinnedConcord' => {
          'version': '0.1.1-flint.5',
          'sha256': 'pinned',
          'sizeBytes': 5,
        },
        _ => null,
      },
    );
  });
  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  // What the card offers once GitHub has answered, or failed to.
  Future<LibraryRelease?> offered(_GitHub github) async {
    final container = ProviderContainer(
      retry: (_, _) => null,
      overrides: [
        libraryReleasesProvider(kLibConcord).overrideWith(
          (_) => ReleasesClient(
            dio: Dio()..httpClientAdapter = github,
          ).fetch(kLibConcord),
        ),
      ],
    );
    addTearDown(container.dispose);
    container.listen(concordReleaseProvider, (_, _) {});
    // The pinned one stands in until the list is there.
    expect(
      (await container.read(concordReleaseProvider.future))!.sha256,
      'pinned',
    );
    try {
      if (!bundled.containsKey(kLibConcord)) {
        await container.read(libraryReleasesProvider(kLibConcord).future);
      }
    } catch (_) {
      // Offered all the same, which is what the tests below look at.
    }
    return container.read(concordReleaseProvider.future);
  }

  test('a new Concord is offered to the app as it is', () async {
    final release = await offered(
      _releases({
        '0.1.1-flint.9': (bridgeAbi: 1, signed: true),
        '0.1.1-flint.10': (bridgeAbi: 1, signed: true),
        '0.1.1-flint.5': (bridgeAbi: 1, signed: true),
      }),
    );
    expect(release!.version, '0.1.1-flint.10');
    expect(release.sha256, 'sha-0.1.1-flint.10');
    expect(release.sizeBytes, 7);
    expect(release.sigUrl, endsWith('v0.1.1-flint.10.aar.sig'));
  });

  test('one for another bridge, or not signed yet, is not', () async {
    final release = await offered(
      _releases({
        '0.2.0-flint.1': (bridgeAbi: 2, signed: true),
        '0.1.1-flint.7': (bridgeAbi: 1, signed: false),
        '0.1.1-flint.6': (bridgeAbi: 1, signed: true),
      }),
    );
    expect(release!.version, '0.1.1-flint.6');
  });

  test('with none that fits, the one the app was built with', () async {
    final release = await offered(
      _releases({'0.2.0-flint.1': (bridgeAbi: 2, signed: true)}),
    );
    expect(release!.version, '0.1.1-flint.5');
  });

  for (final (name, pages) in [
    ('GitHub does not answer', <String, String>{}),
    ('the list is no list', {_api: '{"message": "rate limit exceeded"}'}),
    ('the list is cut short', {_api: '[{"tag_name": "v0.1.1-fl'}),
    ('a release has no name', {_api: '[{"assets": []}]'}),
  ]) {
    test('$name: the one the app was built with', () async {
      final release = await offered(_GitHub(pages));
      expect(release!.version, '0.1.1-flint.5');
      expect(release.bridgeAbi, 1);
    });
  }

  test('an app that carries Concord asks for no list', () async {
    bundled = {...bundled, kLibConcord: '0.1.1-flint.5'};
    final github = _releases({'0.1.1-flint.6': (bridgeAbi: 1, signed: true)});
    final release = await offered(github);
    expect(release!.version, '0.1.1-flint.5');
    expect(github.asked, isEmpty);
  });
}
