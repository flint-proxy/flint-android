import 'package:flint/common/constant.dart';
import 'package:flint/common/system.dart';
import 'package:flint/plugins/method_names.dart';
import 'package:flutter/services.dart';

/// The commands of adb as Android hands them over (AdbPlugin.kt).
class Adb {
  static const _channel = MethodChannel('$packageName/adb');

  const Adb();

  /// Answers each command with [run], a line of JSON, from now on.
  void listen(
    Future<String> Function(
      String command,
      Map<String, String> params,
      String? input,
    )
    run,
  ) {
    _channel.setMethodCallHandler((call) async {
      if (call.method != AdbMethod.run) throw MissingPluginException();
      final args = (call.arguments as Map).cast<String, Object?>();
      return run(
        args['command'] as String,
        (args['params'] as Map).cast<String, String>(),
        args['input'] as String?,
      );
    });
    _channel.invokeMethod<void>(AdbMethod.listening);
  }

  void close() => _channel.setMethodCallHandler(null);
}

final adb = system.isAndroid ? const Adb() : null;
