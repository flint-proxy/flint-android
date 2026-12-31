import 'package:flint/common/compute.dart';
import 'package:flint/enum/enum.dart';
import 'package:flint/models/models.dart';
import 'package:flutter_test/flutter_test.dart';

const _shared = 'https://shared.example/204';
const _outer = 'https://outer.example/204';
const _inner = 'https://inner.example/204';

void main() {
  // The key a tile finds its delay under must be the one the cores answer
  // with: the URL of the last group on the way, the shared one if it has none.
  DelayState delayOf(String name, {String? innerUrl, required DelayMap told}) =>
      computeProxyDelayState(
        proxyName: name,
        testUrl: _outer,
        defaultTestUrl: _shared,
        selectedMap: const {},
        delayMap: told,
        groups: [
          const Group(
            type: GroupType.Selector,
            name: 'TOP',
            now: 'LOW',
            testUrl: _outer,
            all: [
              Proxy(name: 'LOW', type: 'Selector'),
              Proxy(name: 'BAL', type: 'LoadBalance'),
              Proxy(name: 'b', type: 'Vless'),
            ],
          ),
          Group(
            type: GroupType.Selector,
            name: 'LOW',
            now: 'a',
            testUrl: innerUrl,
            all: const [Proxy(name: 'a', type: 'Vless')],
          ),
          const Group(
            type: GroupType.LoadBalance,
            name: 'BAL',
            testUrl: _inner,
            all: [Proxy(name: 'a', type: 'Vless')],
          ),
        ],
      );

  test('a server inside is found at the url of the group that holds it', () {
    const told = {
      _inner: {'a': 54},
    };
    expect(delayOf('TOP', innerUrl: _inner, told: told).delay, 54);
    expect(delayOf('LOW', innerUrl: _inner, told: told).delay, 54);
  });

  test('a group inside without a url is not tested at the outer one', () {
    const told = {
      _shared: {'a': 54},
    };
    expect(delayOf('TOP', told: told).delay, 54);
    expect(delayOf('LOW', innerUrl: '', told: told).delay, 54);
  });

  test('a server and load balancing are members of the outer group', () {
    const told = {
      _outer: {'b': 20, 'BAL': 30},
    };
    expect(delayOf('b', told: told).delay, 20);
    expect(delayOf('BAL', told: told).delay, 30);
  });
}
