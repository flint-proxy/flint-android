# Contributing to Flint for Android

Thank you for considering a contribution to Flint for Android!

## Developer Certificate of Origin (DCO)

Every commit **must** include a `Signed-off-by` trailer certifying the [Developer Certificate of Origin](https://developercertificate.org/):

```sh
git commit -s -m "Describe the observable behavior change"
```

Pull requests without DCO sign-off on all commits cannot be merged.

## Development Setup

- **Flutter:** stable channel (`3.50+`, Dart `^3.11.0`, see `pubspec.yaml`)
- **Android SDK:** API 37 (`compileSdk 37`, `minSdk 29`) and NDK 28
- **Native core:** `dart setup.dart android` downloads the pinned `libmihomo-android` and `libconcord-android` `.aar` and checks their SHA-256 and both signatures: the OpenPGP `.aar.asc` against `android/app/src/main/assets/oviron-signing.pub.asc`, and the hybrid Ed25519 + ML-DSA-65 `.aar.sig` against `android/app/src/main/assets/oviron-signing-hybrid.pub`. It needs `gpg` for the first and a JDK's `java`, such as the one Gradle builds with, for the second (it fetches the pinned BouncyCastle jar for ML-DSA).

```sh
flutter pub get
dart setup.dart android --aar-only   # the pinned native core; tests that load it need it
dart format --output=none --set-exit-if-changed .
flutter analyze --fatal-infos
flutter test
```

Install the local pre-commit hook to run formatting and static analysis automatically:

```sh
ln -s ../../scripts/pre-commit.sh .git/hooks/pre-commit
```

### Checks beyond `flutter test`

- `scripts/lint.sh` runs detekt on the Kotlin sources (needs `detekt` installed) and `flutter analyze`; `scripts/lint.sh kotlin` or `dart` runs one of them.
- Kotlin unit tests: `flutter build apk --config-only` once (it writes the Gradle wrapper and `local.properties`), then `cd android && ./gradlew :common:testDebugUnitTest :service:testDebugUnitTest :app:testDebugUnitTest`.
- The contract of the cores: with an emulator running, `bash scripts/core_contract.sh` runs `android/service/src/androidTest` on both real libraries, `bash scripts/core_contract.sh concord -- TunContractTest` one class on one of them. See [Two cores, one contract](#two-cores-one-contract).
- `python3 scripts/check_locale_parity.py` checks that every `arb/` file has the same keys.
- `dart run dart_code_linter:metrics check-unused-code lib` (also `check-unused-files`, `check-unused-l10n`) is the dead-code check CI runs.
- `bash scripts/check_minified.sh` checks what R8 made of a release build, after `dart setup.dart android --arch arm64`.
- `bash scripts/check_apks.sh --package <id> --version <X.Y.Z> --build <N>` checks the three split APKs of `dart setup.dart android` (one per ABI, package, version, alignment, size and, with `--release-cert`, the release signature); the build and canary workflows run it.

### Two cores, one contract

The app talks to a core only through `CoreAdapter` (`android/service`), so mihomo and Concord can be swapped on the fly. What the app relies on, from the answer to a broken payload to a tunnel that outlives a refused profile, is written once, as the tests in `android/service/src/androidTest/.../contract`, and runs on both real libraries, never on a fake. mihomo is the reference.

- A new action, or a change in what one answers, comes with a contract test. It must pass on both cores.
- Where a core differs, fix its adapter or the core. A difference that stays on purpose is said in the test.
- The repositories of the libraries run the same suite on a build before they release it, through `.github/workflows/core-contract.yaml`.
- People update a core without updating Flint, so a new one must also work in the app they have. With `app: released` the workflow runs the suite of the latest stable release with the native libraries of the new build under the Kotlin side of the old one, as on a phone. A core that cannot pass it raises `bridgeABI`, and that release of Flint is no longer offered it.

### Generated code

- Freezed, JSON and Drift code (`lib/**/generated/`) comes from `dart run build_runner build --delete-conflicting-outputs`. Commit the result.
- **Adding a UI string:** add the key to every file in `arb/` (`intl_en.arb` is the source, with an `@key` description when it has placeholders), then regenerate `lib/l10n/` with the Flutter Intl plugin or `dart pub global run intl_utils:generate`. The generator writes `package:flutter/material.dart` on line 2 of `lib/l10n/l10n.dart`; change it back to `package:material_ui/material_ui.dart`, which is what the project imports.
- **Changing the database:** raise `databaseSchemaVersion` in `lib/database/database.dart`, write the migration step, run `build_runner`, then dump the schema (`dart run drift_dev schema dump lib/database/database.dart drift_schemas/`) and regenerate the migration test helpers (`dart run drift_dev schema generate drift_schemas/ test/generated_migrations/`). Add a migration test beside `test/database/`.

### Test layout

`test/` mirrors `lib/`: `adb`, `common`, `controllers`, `core`, `database`, `enum`, `ingest`, `l10n`, `manager`, `models`, `network_rules`, `plugins`, `profile_routing`, `providers`, `services`, `setup`, `telemetry`, `ui`, `update`, `views` and `library`. `test/helpers/` holds shared test code. `test/fixtures/` holds synthetic inputs (made-up hosts and keys only) and `test/generated_migrations/` is generated by Drift. Put a new test in the directory of the code it covers.

## Coding Conventions

- **English everywhere:** Source code, comments, tests, documentation, commit messages, and PRs use English (localized UI strings belong in `arb/`).
- **Pure-Dart ingest & crypto:** Keep `lib/ingest/`, `lib/common/share_link.dart`, and `lib/common/backup_crypto.dart` free of Flutter UI imports so they stay fast and unit-testable.
- **No silent profile degradation:** Never drop unknown proxy fields silently; keep `support-x25519mlkem768` gated to PQ-capable uTLS fingerprints (`chrome`, `chrome155`, `firefox`, `safari`, `random`, or none given, which becomes `chrome`), and preserve backward compatibility for existing profiles and legacy `backup.zip` archives.
- **No secrets in git or logs:** Never print credentials, subscription URLs with tokens, or private keys. Test fixtures must use synthetic hosts and keys.

## CI Pipeline

`.github/workflows/build.yaml` runs on every pull request and push to `main`:

1. `format` — `dart format` check
2. `analyze` — `flutter analyze --fatal-infos`
3. `dead-code` — unused code, files and l10n keys via `dart_code_linter`
4. `test` — `flutter test`
5. `detekt` — static analysis of the Android Kotlin sources
6. `kotlin-test` — Android unit tests against the pinned core
7. `core-contract` — the contract of the cores on an emulator, on both pinned libraries
8. `locale-parity` — matching key sets across `arb/`, and the same section structure in `README.md` and `README.ru.md`
9. `shellcheck` — `scripts/*.sh`
10. `secrets-scan` — `gitleaks` across the repository history
11. `minified` (pull requests) — an arm64 release build and the R8 check
12. `build` (push to `main` and tags) — split-ABI APKs checked by `scripts/check_apks.sh` (each ABI present, package, version, 16-KB native page-size alignment, size budget, release signature) and the R8 check; on `v*` tags also an emulator smoke test, signed APKs and the GitHub Release

Other workflows: `dco.yaml` fails a pull request from a fork with a commit lacking `Signed-off-by`; `codeql.yaml` runs CodeQL on the Java/Kotlin sources.

`.github/workflows/canary.yaml` publishes a canary build (prerelease `canary-<N>`, package `io.github.oviron.flint.canary`) on each push to the `canary` branch. It runs analysis and tests, checks the package, version, signing certificate, alignment and size of every APK, keeps the last 50 canaries, and is reserved for the maintainer. See [Release channels](README.md#release-channels).

## Documentation

[`docs/ingestion.md`](docs/ingestion.md) describes the pipeline every link, subscription and pasted list goes through before it becomes servers.

`README.ru.md` is a hand-kept translation of `README.md`. Change both in the same pull request; CI fails when their section structure differs. `CONTRIBUTING.md`, `SECURITY.md` and the other project documents are English only.

## Pull Request Checklist

- [ ] Commits signed off with `git commit -s` (DCO)
- [ ] `dart format --output=none --set-exit-if-changed .` passes
- [ ] `flutter analyze --fatal-infos` and `flutter test` pass locally
- [ ] Relevant unit tests and documentation (`README.md`, `CHANGELOG.md`) updated
