import 'dart:async';

import 'package:flint/common/common.dart';
import 'package:flint/l10n/l10n.dart';
import 'package:flint/library/engine_switch.dart';
import 'package:flint/library/model.dart';
import 'package:flint/library/providers.dart';
import 'package:flint/providers/providers.dart';
import 'package:flint/ui/iskra/iskra.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:material_ui/material_ui.dart';

/// The choice of engine: one card for each, with what sets it apart.
class EngineCards extends ConsumerStatefulWidget {
  const EngineCards({super.key});

  @override
  ConsumerState<EngineCards> createState() => _EngineCardsState();
}

class _EngineCardsState extends ConsumerState<EngineCards> {
  @override
  void initState() {
    super.initState();
    // Read again when the page opens and when the core takes a config: the
    // servers left out change with the profile, not with the connection.
    unawaited(
      Future(() {
        if (!mounted) return;
        ref.invalidate(runningCoreProvider);
        // A core may have come out since the page was last open.
        ref.invalidate(libraryReleasesProvider(kLibConcord));
      }),
    );
  }

  @override
  Widget build(BuildContext context) {
    ref.listen(
      appliedCoreProvider.select((s) => s.config),
      (_, _) => ref.invalidate(runningCoreProvider),
    );
    return const Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: IskraSpace.s3,
      children: [
        _EngineCard(label: kLibMihomo),
        _EngineCard(label: kLibConcord),
      ],
    );
  }
}

/// What the card of an engine offers.
enum EngineOffer { none, use, download, update }

/// [current] is the version it would run now, null when the phone has none;
/// [release] the one there is to download.
EngineOffer engineOffer({
  required bool selected,
  required String? current,
  required LibraryRelease? release,
}) {
  if (current == null) {
    return release == null ? EngineOffer.none : EngineOffer.download;
  }
  if (release != null && compareLibraryVersions(release.version, current) > 0) {
    return EngineOffer.update;
  }
  return selected ? EngineOffer.none : EngineOffer.use;
}

/// The version of [label] that would run now: the download picked, the copy in
/// the APK, or the newest download. Null when there is none of them.
String? engineVersion(WidgetRef ref, String label) {
  final active = ref.watch(activeLibraryDirsProvider).value?[label];
  if (active != null) return libVersionFromDir(active).substring(1);
  final bundled = ref.watch(libraryBundledVersionsProvider).value?[label];
  if (bundled != null && bundled.isNotEmpty) return bundled;
  final abi = ref.watch(libraryExpectedAbiProvider).value?[label];
  final installed =
      (ref.watch(installedLibrariesProvider).value ?? const [])
          .where((e) => e.label == label && e.fits(abi))
          .map((e) => e.version)
          .toList()
        ..sort(compareLibraryVersions);
  return installed.lastOrNull;
}

class _EngineCard extends ConsumerWidget {
  final String label;

  const _EngineCard({required this.label});

  Future<void> _use(
    BuildContext context,
    WidgetRef ref, {
    LibraryRelease? download,
    bool update = false,
  }) async {
    final l = AppLocalizations.of(context);
    final name = engineName(label);
    if (download != null || ref.read(isStartProvider)) {
      final ok = await showIskraDialog(
        context: context,
        icon: IskraIcons.chip,
        title: update
            ? l.setEngineUpdateTitle(name)
            : l.setEngineSwitchTitle(name),
        text: download != null
            ? l.setEngineDownloadText(download.sizeBytes.traffic.show)
            : l.setEngineSwitchText,
        confirmLabel: l.libUse,
      );
      if (!ok) return;
    }
    await ref
        .read(engineSwitchProvider.notifier)
        .use(label, download: download);
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final l = AppLocalizations.of(context);
    final t = context.iskra;
    final running = ref.watch(runningCoreProvider).value;
    final selected =
        (ref.watch(selectedEngineProvider).value ?? kLibMihomo) == label;
    final version = engineVersion(ref, label);
    final release = label == kLibConcord
        ? ref.watch(concordReleaseProvider).value
        : null;
    final change = ref.watch(engineSwitchProvider);
    final busy = change?.busy ?? false;
    final mine = change != null && change.label == label ? change : null;
    final offer = engineOffer(
      selected: selected && running?.replaces != label,
      current: version,
      release: release,
    );
    final concord = label == kLibConcord;
    return Semantics(
      container: true,
      child: IskraCard(
        padding: const EdgeInsets.all(IskraSpace.card),
        borderColor: selected ? t.accent : null,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              spacing: IskraSpace.s2,
              children: [
                Expanded(
                  child: Text(
                    engineName(label),
                    style: IskraType.title.copyWith(color: t.text),
                  ),
                ),
                if (running?.label == label)
                  IskraBadge(
                    l.libRunning,
                    icon: IskraIcons.checkCircle,
                    tone: IskraTone.ok,
                  )
                else if (selected && running?.replaces == null)
                  IskraBadge(l.libInUse, tone: IskraTone.accent)
                else if (concord)
                  IskraBadge(l.setEngineNew),
              ],
            ),
            const SizedBox(height: IskraSpace.s1),
            Text(
              concord ? l.setEngineConcordAbout : l.setEngineMihomoAbout,
              style: IskraType.bodyS.copyWith(color: t.text2),
            ),
            const SizedBox(height: IskraSpace.s3),
            for (final (good, text)
                in concord
                    ? [
                        (true, l.setEngineConcordMemory),
                        (true, l.setEngineConcordProfiles),
                        (false, l.setEngineConcordGaps),
                      ]
                    : [
                        (true, l.setEngineMihomoFull),
                        (true, l.setEngineMihomoReady),
                        (false, l.setEngineMihomoMemory),
                      ])
              _Fact(text: text, good: good),
            if (running != null &&
                running.label == label &&
                running.skippedNodes.isNotEmpty) ...[
              const SizedBox(height: IskraSpace.s1),
              Text(
                l.setEngineSkipped(running.skippedNodes.join(', ')),
                style: IskraType.caption.copyWith(color: t.warn),
              ),
            ],
            if (mine != null && !mine.busy) ...[
              const SizedBox(height: IskraSpace.s2),
              _Failure(change: mine),
            ],
            if (mine != null && mine.busy)
              _Progress(change: mine)
            else if (offer != EngineOffer.none) ...[
              const SizedBox(height: IskraSpace.s3),
              IskraButton(
                expand: true,
                variant: concord
                    ? IskraButtonVariant.primary
                    : IskraButtonVariant.secondary,
                icon: offer == EngineOffer.use ? null : IskraIcons.download,
                label: switch (offer) {
                  EngineOffer.download => l.setEngineDownload(
                    release!.sizeBytes.traffic.show,
                  ),
                  EngineOffer.update => l.setEngineUpdate(
                    release!.sizeBytes.traffic.show,
                  ),
                  _ => l.setEngineUse(engineName(label)),
                },
                onPressed: busy
                    ? null
                    : () => unawaited(
                        _use(
                          context,
                          ref,
                          download: offer == EngineOffer.use ? null : release,
                          update: offer == EngineOffer.update,
                        ),
                      ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _Fact extends StatelessWidget {
  final String text;
  final bool good;

  const _Fact({required this.text, required this.good});

  @override
  Widget build(BuildContext context) {
    final t = context.iskra;
    return Padding(
      padding: const EdgeInsets.only(bottom: IskraSpace.s2),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        spacing: IskraSpace.s2,
        children: [
          SizedBox(
            width: 20,
            height: 20,
            child: good
                ? IskraIcon(IskraIcons.check, size: 20, color: t.accentText)
                : Center(
                    child: Container(width: 12, height: 2, color: t.text3),
                  ),
          ),
          Expanded(
            child: Text(
              text,
              style: IskraType.bodyS.copyWith(color: good ? t.text : t.text2),
            ),
          ),
        ],
      ),
    );
  }
}

class _Progress extends ConsumerWidget {
  final EngineSwitchState change;

  const _Progress({required this.change});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final l = AppLocalizations.of(context);
    final t = context.iskra;
    final downloading = change.step == EngineStep.downloading;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: IskraSpace.s2),
        Semantics(
          liveRegion: !downloading,
          child: Text(switch (change.step!) {
            EngineStep.downloading => l.setEngineDownloading(
              change.received.traffic.show,
              change.total.traffic.show,
            ),
            EngineStep.installing => l.setEngineInstalling,
            EngineStep.switching => l.setEngineSwitching,
          }, style: IskraType.bodyS.copyWith(color: t.text)),
        ),
        const SizedBox(height: IskraSpace.s2),
        LinearProgressIndicator(
          value: downloading ? change.progress : null,
          color: t.accent,
          backgroundColor: t.raised,
          borderRadius: IskraRadius.all(IskraRadius.pill),
        ),
        if (downloading) ...[
          const SizedBox(height: IskraSpace.s2),
          Text(
            l.setEngineMeanwhile,
            style: IskraType.caption.copyWith(color: t.text2),
          ),
          Align(
            alignment: Alignment.centerRight,
            child: IskraButton.text(
              label: l.actionCancel,
              onPressed: ref.read(engineSwitchProvider.notifier).cancelDownload,
            ),
          ),
        ],
      ],
    );
  }
}

/// What went wrong with a change of core, and what runs now.
({String title, String now, String reason}) coreChangeFailure(
  AppLocalizations l,
  EngineSwitchState change,
) {
  final name = engineName(change.label);
  return switch (change.error) {
    CoreDidNotStart(:final reason, :final restored) => (
      title: l.setEngineDidNotStart(name),
      now: restored ? l.setEngineRestored : l.setEngineNotRestored,
      reason: reason,
    ),
    final error when isDownloadFailure(error) => (
      title: l.setEngineDidNotDownload(name),
      now: l.setEngineNoChange,
      reason: errorText(error!),
    ),
    final error => (
      title: l.setEngineDidNotInstall(name),
      now: l.setEngineNoChange,
      reason: error == null ? '' : errorText(error),
    ),
  };
}

class _Failure extends StatelessWidget {
  final EngineSwitchState change;

  const _Failure({required this.change});

  @override
  Widget build(BuildContext context) {
    final t = context.iskra;
    final (:title, :now, :reason) = coreChangeFailure(
      AppLocalizations.of(context),
      change,
    );
    return Semantics(
      liveRegion: true,
      child: Text.rich(
        TextSpan(
          children: [
            TextSpan(
              text: '$title. $now',
              style: IskraType.bodyS.copyWith(color: t.danger),
            ),
            if (reason.isNotEmpty)
              TextSpan(
                text: '\n$reason',
                style: IskraType.caption.copyWith(color: t.text2),
              ),
          ],
        ),
      ),
    );
  }
}
