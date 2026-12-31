import 'package:collection/collection.dart';

const kLibMihomo = 'mihomo';
const kLibConcord = 'concord';

/// Orders wrapper versions such as `0.3.17`, `0.3.18-compat.1` and
/// `0.3.18-full.2`: by the main-line base, then a line build after the base
/// it is built on, then by line and build number.
int compareLibraryVersions(String a, String b) {
  final (baseA, lineA) = _splitLine(a);
  final (baseB, lineB) = _splitLine(b);
  final byBase = _compareDotted(baseA, baseB);
  if (byBase != 0) return byBase;
  // `-flint.N` follows the builds made before under other names.
  final flintA = isFlintBuild(a), flintB = isFlintBuild(b);
  if (flintA != flintB) return flintA ? 1 : -1;
  if (lineA.isEmpty || lineB.isEmpty) {
    return (lineA.isEmpty ? 0 : 1) - (lineB.isEmpty ? 0 : 1);
  }
  return _compareDotted(lineA, lineB);
}

/// Whether [version] is `<upstream>-flint.<n>`, as every core is named since
/// Flint 1.1; the older names are no longer offered for download.
bool isFlintBuild(String version) => version.contains('-flint.');

(String, String) _splitLine(String version) {
  final dash = version.indexOf('-');
  return dash < 0
      ? (version, '')
      : (version.substring(0, dash), version.substring(dash + 1));
}

int _compareDotted(String a, String b) {
  final pa = a.split('.');
  final pb = b.split('.');
  for (var i = 0; i < pa.length && i < pb.length; i++) {
    final na = int.tryParse(pa[i]);
    final nb = int.tryParse(pb[i]);
    final d = na != null && nb != null
        ? na.compareTo(nb)
        : pa[i].compareTo(pb[i]);
    if (d != 0) return d;
  }
  return pa.length.compareTo(pb.length);
}

String repoFor(String label) => label == kLibConcord
    ? 'flint-proxy/libconcord-android'
    : 'flint-proxy/libmihomo-android';

/// The engine as its authors write it.
String engineName(String label) => label == kLibConcord ? 'Concord' : 'mihomo';

// A wrapper release as advertised by its metadata.json GitHub release asset.
class LibraryRelease {
  final String label; // mihomo (the wrapper repo)
  final String version; // wrapper tag without leading v, e.g. "0.1.4"
  final String coreName;
  final String coreVersion; // bundled core, e.g. v1.19.26
  final int bridgeAbi;
  final List<String> abis;
  final String aarUrl;
  final String ascUrl;
  final String sigUrl;
  final String sha256;
  final int sizeBytes; // of the .aar, 0 when unknown

  const LibraryRelease({
    required this.label,
    required this.version,
    required this.coreName,
    required this.coreVersion,
    required this.bridgeAbi,
    required this.abis,
    required this.aarUrl,
    required this.ascUrl,
    required this.sigUrl,
    required this.sha256,
    this.sizeBytes = 0,
  });

  /// The Concord this app was built with: known without asking GitHub, down to
  /// its SHA-256.
  factory LibraryRelease.concord({
    required String version,
    required String sha256,
    required int sizeBytes,
    required int bridgeAbi,
    required String deviceAbi,
  }) {
    final aar =
        'https://github.com/${repoFor(kLibConcord)}/releases/download/'
        'v$version/libconcord-android-v$version.aar';
    return LibraryRelease(
      label: kLibConcord,
      version: version,
      coreName: kLibConcord,
      coreVersion: 'v$version',
      bridgeAbi: bridgeAbi,
      abis: [deviceAbi],
      aarUrl: aar,
      ascUrl: '$aar.asc',
      sigUrl: '$aar.sig',
      sha256: sha256,
      sizeBytes: sizeBytes,
    );
  }

  bool compatibleWith({required int? expectedAbi, required String deviceAbi}) =>
      expectedAbi != null &&
      bridgeAbi == expectedAbi &&
      abis.contains(deviceAbi);
}

/// The newest of [releases] that this app can run on this phone.
LibraryRelease? newestRelease(
  Iterable<LibraryRelease> releases, {
  required int? expectedAbi,
  required String deviceAbi,
}) => releases
    .where(
      (r) => r.compatibleWith(expectedAbi: expectedAbi, deviceAbi: deviceAbi),
    )
    .sorted((a, b) => compareLibraryVersions(a.version, b.version))
    .lastOrNull;

class InstalledLibrary {
  final String label;
  final String version;
  final String dir;
  final int sizeBytes;
  final int? bridgeAbi; // null for a core installed before it was recorded

  const InstalledLibrary({
    required this.label,
    required this.version,
    required this.dir,
    required this.sizeBytes,
    this.bridgeAbi,
  });

  /// Whether this app can load it: an app update may speak another bridge.
  bool fits(int? expectedAbi) =>
      bridgeAbi == null || expectedAbi == null || bridgeAbi == expectedAbi;

  factory InstalledLibrary.fromMap(Map<String, dynamic> m) => InstalledLibrary(
    label: m['label'] as String,
    version: m['version'] as String,
    dir: m['dir'] as String,
    sizeBytes: (m['sizeBytes'] as num?)?.toInt() ?? 0,
    bridgeAbi: (m['bridgeAbi'] as num?)?.toInt(),
  );
}

// Where the core that answers JNI calls in :remote comes from (LoadedCore.kt).
enum RunningCoreSource { selected, bundled, unknown }

// A selected core :remote could not load: it dropped the selection and ran the
// APK copy, or mihomo in place of Concord. Kept until the user picks a core
// again or dismisses it.
class CoreLoadFailure {
  final String label;
  final String dir; // empty for a core with no folder of its own
  final String reason;
  final DateTime? at;

  const CoreLoadFailure({
    this.label = kLibMihomo,
    required this.dir,
    required this.reason,
    this.at,
  });

  factory CoreLoadFailure.fromMap(Map<String, dynamic> m) {
    final at = (m['at'] as num?)?.toInt();
    return CoreLoadFailure(
      label: m['label'] as String? ?? kLibMihomo,
      dir: m['dir'] as String? ?? '',
      reason: m['reason'] as String? ?? '',
      at: at == null ? null : DateTime.fromMillisecondsSinceEpoch(at),
    );
  }

  String get version => libVersionFromDir(dir);
}

class RunningCore {
  final String label;
  final String? selectedDir; // dir the loader used; null = the APK copy
  final List<String>
  cores; // per mapped libclash.so: selected, bundled or a dir
  final CoreLoadFailure? loadFailure;
  final List<String> skippedNodes; // servers the core cannot run

  const RunningCore({
    this.label = kLibMihomo,
    required this.selectedDir,
    required this.cores,
    this.loadFailure,
    this.skippedNodes = const [],
  });

  factory RunningCore.fromMap(Map<String, dynamic> m) {
    final failed = m['failed'];
    final rawLabel = m['label'] as String?;
    return RunningCore(
      label: rawLabel != null && rawLabel.isNotEmpty ? rawLabel : kLibMihomo,
      selectedDir: m['selected'] as String?,
      cores: (m['cores'] as List? ?? const []).map((e) => '$e').toList(),
      loadFailure: failed is Map
          ? CoreLoadFailure.fromMap(failed.cast<String, dynamic>())
          : null,
      skippedNodes: (m['skipped'] as List? ?? const [])
          .map((e) => '$e')
          .toList(),
    );
  }

  // Two mapped copies mean the selected libclash.so has no DT_SONAME: it
  // loaded, but libmihomo-jni.so bound to the APK copy by name.
  RunningCoreSource get source {
    if (cores.contains('bundled')) return RunningCoreSource.bundled;
    if (cores.length == 1 && cores.single == 'selected') {
      return RunningCoreSource.selected;
    }
    return RunningCoreSource.unknown;
  }

  /// The engine that was picked but did not load, so this one runs instead.
  String? get replaces => loadFailure != null && loadFailure!.label != label
      ? loadFailure!.label
      : null;

  bool get selectionFailed =>
      selectedDir != null && source != RunningCoreSource.selected;
}

// filesDir/libs/<label>-v<version> → v<version>.
String libVersionFromDir(String dir) {
  final name = dir.split('/').last;
  final sep = name.indexOf('-v');
  return sep > 0 ? 'v${name.substring(sep + 2)}' : name;
}

/// The core to run: an engine, and the folder of the version downloaded for it,
/// null for the copy in the APK.
class CorePick {
  final String label;
  final String? dir;

  const CorePick(this.label, [this.dir]);

  @override
  bool operator ==(Object other) =>
      other is CorePick && other.label == label && other.dir == dir;

  @override
  int get hashCode => Object.hash(label, dir);

  @override
  String toString() => dir == null
      ? engineName(label)
      : '${engineName(label)} '
            '${libVersionFromDir(dir!)}';
}

/// A change of core under a running tunnel, kept on disk until its outcome is
/// known: an app that dies meanwhile settles it at its next launch.
class CoreChange {
  final CorePick before;
  final CorePick next;

  const CoreChange({required this.before, required this.next});

  /// Null for a record that does not read.
  static CoreChange? fromJson(Object? json) {
    if (json case {'before': final before, 'next': final next}) {
      final from = _pick(before), to = _pick(next);
      if (from != null && to != null) return CoreChange(before: from, next: to);
    }
    return null;
  }

  static CorePick? _pick(Object? json) => switch (json) {
    {'label': final String label}
        when label == kLibMihomo || label == kLibConcord =>
      CorePick(label, json['dir'] as String?),
    _ => null,
  };

  Map<String, Object?> toJson() => {
    for (final (key, pick) in [('before', before), ('next', next)])
      key: {'label': pick.label, 'dir': ?pick.dir},
  };
}

/// A core that was picked did not run, or the tunnel did not come up with it.
class CoreDidNotStart implements Exception {
  final CorePick pick;
  final String reason;

  /// The core before is back, with the tunnel if that ran.
  final bool restored;

  const CoreDidNotStart(this.pick, this.reason, {required this.restored});

  @override
  String toString() => '$pick: $reason';
}
