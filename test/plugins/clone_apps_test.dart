import 'package:bett_box/plugins/clone_apps.dart';
import 'package:flutter_test/flutter_test.dart';

const _clone = CloneApp(
  userId: 999,
  packageName: 'com.example.chat',
  uid: 99910123,
);
const _clone10 = CloneApp(
  userId: 10,
  packageName: 'com.example.mail',
  uid: 1010124,
);

bool _covered({
  required bool accessEnable,
  required bool acceptMode,
  List<String> acceptList = const [],
  List<String> rejectList = const [],
  List<CloneApp> clones = const [_clone],
}) {
  return clonesCoveredByVpn(
    accessEnable: accessEnable,
    acceptMode: acceptMode,
    acceptList: acceptList,
    rejectList: rejectList,
    clones: clones,
  );
}

void main() {
  group('clonesCoveredByVpn', () {
    test('is false without clones', () {
      expect(
        _covered(accessEnable: false, acceptMode: true, clones: const []),
        isFalse,
      );
    });

    test('covers clones in global mode', () {
      expect(_covered(accessEnable: false, acceptMode: true), isTrue);
    });

    test('covers a clone whose main package is allowed', () {
      expect(
        _covered(
          accessEnable: true,
          acceptMode: true,
          acceptList: const ['com.example.chat'],
        ),
        isTrue,
      );
    });

    test('covers a selected clone entry', () {
      expect(
        _covered(
          accessEnable: true,
          acceptMode: true,
          acceptList: const ['999:com.example.chat'],
        ),
        isTrue,
      );
    });

    test('ignores an unselected clone in whitelist mode', () {
      expect(
        _covered(
          accessEnable: true,
          acceptMode: true,
          acceptList: const ['com.example.other'],
        ),
        isFalse,
      );
    });

    test('covers a clone whose main package is not rejected', () {
      expect(
        _covered(
          accessEnable: true,
          acceptMode: false,
          rejectList: const ['com.example.other'],
        ),
        isTrue,
      );
    });

    test('excludes a clone whose main package is rejected', () {
      expect(
        _covered(
          accessEnable: true,
          acceptMode: false,
          rejectList: const ['com.example.chat'],
        ),
        isFalse,
      );
    });

    test('rejecting only the clone entry does not exclude the clone', () {
      // Android resolves the main package to every user, so the
      // clone stays in the VPN uid set in blacklist mode.
      expect(
        _covered(
          accessEnable: true,
          acceptMode: false,
          rejectList: const ['999:com.example.chat'],
        ),
        isTrue,
      );
    });

    test('covers a user 10 clone entry', () {
      expect(
        _covered(
          accessEnable: true,
          acceptMode: true,
          acceptList: const ['10:com.example.mail'],
          clones: const [_clone10],
        ),
        isTrue,
      );
    });

    test('mixed clones: any covered clone counts', () {
      expect(
        _covered(
          accessEnable: true,
          acceptMode: true,
          acceptList: const ['com.example.mail'],
          clones: const [_clone, _clone10],
        ),
        isTrue,
      );
      expect(
        _covered(
          accessEnable: true,
          acceptMode: false,
          rejectList: const ['com.example.chat', 'com.example.mail'],
          clones: const [_clone, _clone10],
        ),
        isFalse,
      );
    });
  });

  group('mergeCloneApps (partial boot enumeration)', () {
    test('keeps cached clones missing from a partial enumeration', () {
      final merged = mergeCloneApps(
        const [_clone, _clone10],
        const [_clone10],
      );
      expect(merged.map((e) => e.key), containsAll(['999:com.example.chat', '10:com.example.mail']));
    });

    test('enumerated uid wins on conflict', () {
      const updated = CloneApp(
        userId: 999,
        packageName: 'com.example.chat',
        uid: 99910999,
      );
      final merged = mergeCloneApps(const [_clone], const [updated]);
      expect(merged.single.uid, 99910999);
    });

    test('checked clone entry covers even with empty cache', () {
      expect(
        _covered(
          accessEnable: true,
          acceptMode: true,
          acceptList: const ['999:com.example.chat'],
          clones: const [],
        ),
        isTrue,
      );
    });

    test('checked clone entry is ignored while access control is off', () {
      expect(
        _covered(
          accessEnable: false,
          acceptMode: true,
          acceptList: const ['999:com.example.chat'],
          clones: const [],
        ),
        isFalse,
      );
    });
  });

  group('CloneApp cache', () {
    test('round-trips through cacheLine', () {
      expect(CloneApp.parseCache(_clone.cacheLine), _clone);
      expect(CloneApp.parseCache('bad line'), isNull);
    });
  });
}
