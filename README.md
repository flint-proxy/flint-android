<div align="center">

<a href="https://github.com/flint-proxy"><img src="https://raw.githubusercontent.com/flint-proxy/.github/main/brand/banner-flint-android.jpg" alt="Flint for Android: proxy client with a choice of two cores" width="100%"></a>

**Open-source Android proxy client with a choice of two cores, mihomo and Concord — no ads, nothing sent without your consent.** Crash reports and usage statistics are opt-in and go to our own server; see [PRIVACY.md](PRIVACY.md).

**English** · [Русский](README.ru.md)

<p>
  <a href="https://github.com/flint-proxy/flint-android/releases/latest"><img src="https://img.shields.io/github/v/release/flint-proxy/flint-android?style=flat-square&color=FF6B00&logo=github" alt="Latest Release"></a>
  <a href="https://github.com/flint-proxy/flint-android/actions/workflows/build.yaml"><img src="https://img.shields.io/github/actions/workflow/status/flint-proxy/flint-android/build.yaml?branch=main&style=flat-square&logo=githubactions&logoColor=white&label=CI" alt="CI Status"></a>
  <a href="https://github.com/flint-proxy/flint-android/releases/latest"><img src="https://img.shields.io/badge/Android-10%2B%20(API%2029%E2%80%9337)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 10+"></a>
  <a href="https://github.com/flint-proxy/libmihomo-android"><img src="https://img.shields.io/badge/core-mihomo%20%C2%B7%20Concord-162B3D?style=flat-square" alt="mihomo and Concord"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/flint-proxy/flint-android?style=flat-square&color=2B6CB0" alt="GPL-3.0 License"></a>
</p>

<p>
  <a href="#screenshots">Screenshots</a> ·
  <a href="#features">Features</a> ·
  <a href="#install">Install</a> ·
  <a href="#building-from-source">Build</a> ·
  <a href="#license--acknowledgements">License</a> ·
  <a href="https://github.com/flint-proxy/flint">Desktop App</a>
</p>

</div>

---

Flint runs its proxy core directly inside Android via **100% native JNI** — no local REST controller overhead. The cores come as `.aar` files built in their own repositories and checked by SHA-256, OpenPGP (`.aar.asc`) and hybrid Ed25519 + ML-DSA-65 (`.aar.sig`) signatures, keeping this repository free of C/C++/Go/Rust build chains.

### Two cores

| | **mihomo** *(default)* | **Concord** |
| :--- | :--- | :--- |
| What it is | The Go core of the Clash family, proven over years | A young core written in Rust that reads the same profiles |
| Where it is | Built into the app | Downloaded when you pick it (about 60 MB), the newest this version of Flint can run; signatures checked on the phone |
| Memory | More | Less |
| Protocols | Everything Flint can import | Most of it; a server with settings it does not support stays in its groups but does not work, and Flint names it; the others work |
| Source | [flint-proxy/libmihomo-android](https://github.com/flint-proxy/libmihomo-android) on [flint-proxy/mihomo](https://github.com/flint-proxy/mihomo) | [flint-proxy/libconcord-android](https://github.com/flint-proxy/libconcord-android) on [flint-proxy/concord](https://github.com/flint-proxy/concord), a fork of [concord-net/concord](https://github.com/concord-net/concord) |

Switch in Settings → Advanced → Core; profiles stay as they are. If Concord does not start, Flint runs mihomo and says so. Both cores are versioned `<upstream version>-flint.<build>`.

Looking for macOS, Windows, or Linux? See the companion desktop client: **[flint-proxy/flint](https://github.com/flint-proxy/flint)**.

## Screenshots

<div align="center">
<table>
  <tr>
    <td align="center" width="25%">
      <picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/android-dashboard-dark.png">
        <source media="(prefers-color-scheme: light)" srcset="docs/screenshots/android-dashboard-light.png">
        <img src="docs/screenshots/android-dashboard-dark.png" alt="Home" width="200">
      </picture>
      <br><sub><b>Home</b> — connection status, exit &amp; profile</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/android-proxies-dark.png" alt="Servers" width="200">
      <br><sub><b>Servers</b> — groups, protocols &amp; latency test</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/android-theme-dark.png" alt="Appearance" width="200">
      <br><sub><b>Appearance</b> — Material You &amp; Captain Flint icon</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/android-core-dark.png" alt="Core" width="200">
      <br><sub><b>Core</b> — mihomo or Concord</sub>
    </td>
  </tr>
</table>
</div>

## Features

- **Paste-and-go onboarding:** paste a share link (`VLESS` including `XHTTP`, `Hysteria2`, `Trojan`, `Shadowsocks`, `VMess`), base64 subscription, URL, or scan a QR code via CameraX + zxing-cpp. Flint generates a leak-hardened full-tunnel profile and verifies connectivity with an HTTP-204 probe before showing *Connected*.
- **Unified interface & in-place editor:** Home, Servers, Editor, Settings, and Diagnostics on one design system. Edit Lists, Scenarios, per-app rules, nodes, groups, overrides, and raw YAML in place over a lossless round-trip, with core validation before saving.
- **Per-profile app routing & atomic VPN rebuilds:** *All*, *Selected*, or *Except* modes applied by Android itself, with atomic VPN-to-VPN tunnel rebuilds (no traffic leak window when rules or options change).
- **Network Rules & Live Updates:** a background observer that automatically toggles VPN or switches profiles based on your current network (*Named Wi-Fi*, *Any Wi-Fi*, *Any Cellular*), plus Live Updates in the status bar chip and on the lock screen (Android 16 QPR1 and newer).
- **Scripts & AI agents:** a computer on the other end of `adb` can turn Flint on and off and manage profiles, network rules and servers, with the screen off and the app closed. See [Control over adb](docs/adb.md).
- **Choice of core & bundled GeoSite:** mihomo with current browser fingerprints (such as `chrome155`) out of the box, or Concord in two taps, each updatable on its own in Settings. Ships with a bundled GeoSite baseline + background auto-update so the first connection never stalls when GitHub is blocked.
- **Subscriptions & quotas:** Xray/V2Ray, sing-box, SIP008, and `proxies:`-only Clash YAML subscription ingest with per-group organization and traffic/expiry quota display, plus passthrough for full Clash configs.
- **Built-in diagnostics:** live history of resolved DNS queries, on-demand IP quality & exit check over HTTPS-only sources (works even on strict `MATCH,REJECT` profiles), a configurable tunnel MTU, and support for the Android 17 local-network permission.
- **Encrypted backups & transport hardening:** WebDAV backups are encrypted client-side with `AES-256-GCM` + `Argon2id` (with full backward compatibility for legacy plaintext `backup.zip` archives), release builds trust system CAs only, VLESS REALITY uses post-quantum key exchange where the fingerprint supports it, and WireGuard profiles without `pre-shared-key` emit a non-blocking warning recommending a 256-bit PSK.
- **In-app auto-updates:** stable builds check GitHub Releases daily and canary builds hourly, each only within its own channel (or manually in *Settings → About*). Updates download directly over the physical network with automatic local-proxy fallback when the VPN is active, and are checked against the GitHub SHA-256 digest, matching ABI, monotonic version code, package and signing certificate before installing via Android `PackageInstaller`.
- **Material You & Captain Flint icon:** adaptive light/dark/AMOLED themes, dynamic colors, multi-language localization (`en`, `ru`, `ja`, `zh_CN`), and an optional **Captain Flint** pirate icon in *Settings → Appearance* applied across the launcher (including Material You monochrome), splash screen, Quick Settings tile, widget, shortcut, Recents, and notifications where supported by the OS.

## Install

Flint needs Android 10 (API 29) or newer; Android 7–9 devices stay on the last release that supported them (see the [changelog](CHANGELOG.md)).

Download the APK matching your device ABI from [GitHub Releases](https://github.com/flint-proxy/flint-android/releases/latest) (subsequent releases update in-app automatically):

| File | Devices |
| :--- | :--- |
| `Flint-<version>-android-arm64-v8a.apk` | Most modern Android phones & tablets *(recommended)* |
| `Flint-<version>-android-armeabi-v7a.apk` | Older 32-bit ARM devices |
| `Flint-<version>-android-x86_64.apk` | Android emulators & x86_64 tablets |

Or install via ADB:

```bash
adb install -r Flint-<version>-android-arm64-v8a.apk
```

### Control from a computer

With `adb` connected, one line asks Flint anything it can do, and the answer is JSON ([all commands](docs/adb.md)):

```bash
adb shell "content read --uri 'content://io.github.oviron.flint.adb/status'"
```

With [Flint for desktop](https://github.com/flint-proxy/flint) installed, `flintctl phone status` does the same, and `flintctl mcp` gives it to an AI agent such as Claude Code or Codex.

### Release channels

| Channel | App | Package ID | Where it comes from | Updates |
| :--- | :--- | :--- | :--- | :--- |
| **Stable** | Flint | `io.github.oviron.flint` | [Latest release](https://github.com/flint-proxy/flint-android/releases/latest) (`vX.Y.Z`) | in-app, to newer stable releases only |
| **Canary** | Flint Canary | `io.github.oviron.flint.canary` | prereleases `canary-<N>` on the [Releases](https://github.com/flint-proxy/flint-android/releases) page | in-app, to newer canary builds only |
| **Dev** | Flint Dev | `io.github.oviron.flint.dev` | local builds from source | none |

The channels are separate apps: they install side by side, each with its own profiles and settings. Android runs one VPN at a time, so turning one on turns the other off.

Canary builds carry the newest work, often several times a day, and may break. Their APKs are named `Flint-<X.Y.Z>-canary.<N>-android-<abi>.apk`, and only the last 50 are kept. Stable Flint never offers a canary; to leave the canary channel, uninstall Flint Canary.

## Building from Source

<details>
<summary><b>Build & development setup</b></summary>

Requires **Flutter**, **Android SDK platform 37**, and **NDK 28**. `./gradlew` is not invoked directly — use `setup.dart`:

```bash
git clone https://github.com/flint-proxy/flint-android.git
cd flint-android
dart setup.dart android          # all 3 ABIs; add --arch arm64 for a single ABI
```

The script downloads the pinned `libmihomo-android-<version>.aar` and `libconcord-android-<version>.aar` into `android/core/libs/`, verifies the SHA-256 checksum, OpenPGP signature (`android/app/src/main/assets/oviron-signing.pub.asc`) and hybrid Ed25519 + ML-DSA-65 signature (`android/app/src/main/assets/oviron-signing-hybrid.pub`) of each, and builds split APKs into `dist/`. Without the release signing key these are **Flint Dev** (`io.github.oviron.flint.dev`) builds. Canary and dev builds carry both cores; the stable app leaves Concord to the download (`ORG_GRADLE_PROJECT_flintConcord=download` does the same in a dev build).

**Pre-commit hook** (when Dart files are staged: `dart format` on them, `flutter analyze --fatal-infos` on the project):

```bash
ln -s ../../scripts/pre-commit.sh .git/hooks/pre-commit
```

CI (`build.yaml`) runs formatting, static analysis, unit & widget tests, DCM dead-code checks, Kotlin `detekt`, locale key parity, `shellcheck`, `gitleaks`, 16-KB native library page-size verification, and an Android emulator boot/launch smoke test on release tags. Canary builds come from `canary.yaml` on each push to the `canary` branch: analysis and tests, then package, version, signature, alignment and size checks of every APK before the prerelease is published.

</details>

## Flint Ecosystem

Part of [Flint](https://github.com/flint-proxy): apps for macOS, Windows, Linux, Android and routers on two cores, mihomo and Concord. The [organization page](https://github.com/flint-proxy#how-the-repositories-fit-together) shows every repository and what depends on what.

## Contributing & Security

- See [CONTRIBUTING.md](CONTRIBUTING.md) for development setup, CI checks, and the **Developer Certificate of Origin (DCO)** (`git commit -s`) requirement.
- See [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) for community standards.
- See [SECURITY.md](SECURITY.md) for reporting security vulnerabilities privately via GitHub Security Advisories.

## License & Acknowledgements

Released under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE). Bundled fonts, geo data and other third-party work are listed in [NOTICE.md](NOTICE.md).

Flint for Android is a modified derivative work originally based on [chen08209/FlClash](https://github.com/chen08209/FlClash) (GPL-3.0), independently developed and maintained since May 2026.

- [chen08209/FlClash](https://github.com/chen08209/FlClash) — original application codebase (GPL-3.0).
- [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo) — proxy core (GPL-3.0).
- [concord-net/concord](https://github.com/concord-net/concord) — proxy core (GPL-3.0).
- [flint-proxy/libmihomo-android](https://github.com/flint-proxy/libmihomo-android) — native JNI bridge `.aar` (GPL-3.0).
- [MetaCubeX/ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) — reference patterns for the Android JNI bridge.
