import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

/// The argument main() gets when the app starts without a screen, for a
/// command of adb (android's adb/HeadlessEngine.kt).
const headlessArgument = 'headless';

/// Whether the person has seen the app since it started. False only of one
/// started for adb, until a screen takes it over: it connects nothing by
/// itself, looks for no updates and draws no pages.
class AppShown extends Notifier<bool> {
  @override
  bool build() => true;

  void update(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) this.state = true;
  }
}

final appShownProvider = NotifierProvider<AppShown, bool>(AppShown.new);

/// Runs [body] once the app is seen, at once when it is.
void whenShown(Ref ref, void Function() body) {
  if (ref.read(appShownProvider)) return body();
  late final ProviderSubscription<bool> waiting;
  waiting = ref.listen(appShownProvider, (_, shown) {
    if (!shown) return;
    waiting.close();
    body();
  });
}
