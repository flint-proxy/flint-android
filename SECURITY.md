# Security Policy

## Supported Versions

Security updates are applied to the latest stable release:

| Version | Supported |
| :--- | :--- |
| Latest stable release (`vX.Y.Z`) | Yes |
| Older stable releases | No |
| Canary builds (`X.Y.Z-canary.N`) | Only the newest; fixes ship as the next canary |

A canary build is published as the GitHub prerelease tagged `canary-<N>`, where `N` is the workflow run number; the app inside reports the version `X.Y.Z-canary.N` (the same `N`, with `X.Y.Z` taken from `pubspec.yaml`). Reports against a canary build are welcome; note its version from *About*.

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities.

Report vulnerabilities privately through **GitHub Private Security Advisories**:

- [Report a vulnerability on GitHub](https://github.com/flint-proxy/flint-android/security/advisories/new)

Include as much detail as possible to reproduce the issue (app version, Android version, profile or configuration snippet with secrets redacted, and steps to reproduce). We aim to acknowledge reports within 72 hours and coordinate a fix before public disclosure.

## Scope

In scope:
- Credential or profile secret leakage (storage permissions, logs, backups, QR/deep-link ingest)
- Transport security, certificate validation, and WebDAV backup cryptography
- In-app auto-update and native core `.aar` verification (checksum, OpenPGP `.aar.asc`, hybrid Ed25519 + ML-DSA-65 `.aar.sig`, APK metadata checks)
- Native JNI / `VpnService` traffic leaks or privilege boundaries

Out of scope:
- Vulnerabilities in the `MetaCubeX/mihomo` or `concord-net/concord` cores themselves (report upstream, or to `flint-proxy/libmihomo-android` or `flint-proxy/libconcord-android` if specific to our builds)
- Issues requiring physical root access to an unlocked device
