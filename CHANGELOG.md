# Changelog

Notable changes follow [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).
Release tags use `vMAJOR.MINOR.PATCH` and identify deployed Git commits, independently
of the Maven artifact version. See the [release steps](deploy/README.md#release-versioning).

## [Unreleased]

## [0.3.0] - 2026-12-02

### Added
- Listing publish/unpublish through the Trade internal API, plus the Trade stub.
- Deployed commit: `bdda126` (current deployed release).

## [0.2.0] - 2026-12-02

### Added
- M2-02 listing CRUD, public listing reads and listing database provisioning.
- Deployed commit: `3e42efc`.

## [0.1.0] - 2026-12-01

### Added
- M0 engineering foundation and M1 authentication stack: user accounts, JWTs,
  refresh rotation, logout revocation and gateway/resource-server authentication.
- First server deployment and correlated firewall errors.
- Deployed commit: `71c7b16`.

[Unreleased]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.3.0...HEAD
[0.3.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/MortyYJT/melbourne-marketplace/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/MortyYJT/melbourne-marketplace/tree/v0.1.0
