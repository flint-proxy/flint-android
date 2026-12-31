import 'package:flint/common/constant.dart';
import 'package:flint/core/lib.dart';
import 'package:flint/enum/enum.dart';
import 'package:flint/models/models.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  ActionResult reply(Object? data, [ResultType code = ResultType.success]) =>
      ActionResult(method: ActionMethod.testDelay, data: data, code: code);

  test('a delay and a server that did not answer are what the core says', () {
    expect(delayOutcome(reply(54)), 54);
    expect(delayOutcome(reply(-1)), -1);
  });

  test('a refusal, no number and no reply say nothing of the server', () {
    expect(delayOutcome(reply(-1, ResultType.error)), delayNoAnswer);
    expect(delayOutcome(reply('no such method')), delayNoAnswer);
    expect(delayOutcome(null), delayNoAnswer);
  });
}
