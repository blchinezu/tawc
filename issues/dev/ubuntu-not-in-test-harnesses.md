# Ubuntu 24.04 is not covered by the test harnesses

Ubuntu 24.04 ships as a supported distro (notes/distro-options.md "Ubuntu"), but neither harness knows it:

- `scripts/run-integration-tests.sh` rejects the `ubuntu` distro key (`set_required_packages` has cases for arch, manjaro, void, debian-sid). An `ubuntu` case can't just copy Debian's list: its `firefox` is a snap stub that the `snapd` pin makes uninstallable, so Firefox needs Mozilla's apt repo first (as `assets/apps/firefox/debian.sh` does), `libgtk-3-0` is `libgtk-3-0t64` in noble, and noble has no `mesa-utils-extra` (checked 2026-12-19 against noble arm64 main + universe; the rest of Debian's list exists).
- `scripts/test-app-scripts.sh` has `debian-*` and `arch-*` flavors only, so the Install apps scripts are not run against noble and `app.json` sizes are Debian sid's. A `ubuntu-*` flavor would build its base from the verified `ubuntu-base` tarball (`UbuntuSha256Resolver`) and replay `AptCommon.configure` with Ubuntu's suites, components and `snapd` pin.

Until then Ubuntu changes are checked by hand on a device.
