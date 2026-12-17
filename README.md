# Pico Aurox Cart CFW

Clean-room **RP2040 (Raspberry Pi Pico)** custom firmware and **Android** companion app (Kotlin + Shizuku `UserService` + AIDL + C++ JNI `USBDEVFS_BULK`) for the **Auroxin v2.1** N64 cartridge dumper board layout.

## Architecture & Guardrails

- **Vendor USB Mode:** Uses TinyUSB with `CFG_TUD_VENDOR = 1` and `CFG_TUD_MSC = 0` by default with the `"N64P"` binary command protocol (`shared/include/protocol.h`), avoiding mass-storage auto-mounts or stray `LOST.DIR` writes.
- **No-Cart Boot & Default-Locked `/WE`:** Boots without halting when no cartridge is present (`CART_STATE_NONE`) or a header is unreadable. `/WE` (`GPIO 18`) defaults to `GPIO_IN` with pull-up, and write/erase commands require `CMD_ARM_WRITE` (magic + cartridge header CRC32), verified prior backup, and two-step confirmation, with automatic disarm on timeout, reset, or USB disconnect.
- **Bundled `.uf2` Assets:** CI builds/stages `custom_dumper.uf2` and `factory_aurox.uf2` into `android/app/src/main/assets/` prior to packaging so the app can flash custom firmware or revert via `RPI-RP2` BOOTSEL (`BOOT` button or `CMD_REBOOT_BOOTSEL`).
- **Android USB & Storage:** Uses Shizuku `UserService` over AIDL with native C++ JNI (`USBDEVFS_BULK`), SHA-256 backup verification (`WriteGuardManager`), and export to `Download/PicoAuroxCartCFW/`.

## Repository Layout

- `.github/workflows/` — GitHub Actions CI for UF2 compilation, asset staging, signed APK packaging, and simulation tests (`simulate-e2e.yml`).
- `firmware/` — RP2040 CMake + TinyUSB firmware source (`main.c`, `bus_n64.[ch]`, `protocol_handler.[ch]`, `usb_descriptors.c`, `tusb_config.h`).
- `android/` — Android Gradle + Kotlin + AIDL + NDK/CMake companion app (`app/src/main/assets/`, `cpp/n64p_jni.cpp`, `java/com/auroxaddon/app/`).
- `shared/include/` — Shared `"N64P"` protocol definitions (`protocol.h`).
- `tests/sim/` — Host hardware/protocol simulator (`fw_hw_sim.c`), JNI/lifecycle E2E harness (`jni_e2e_harness.cpp`), and mock SDK headers.

## CI & Release Signing

- `.github/workflows/build-uf2-and-apk.yml` compiles `custom_dumper.uf2` and `factory_aurox.uf2`, stages both into `android/app/src/main/assets/`, and builds **only the signed release APK** (`assembleRelease`) verified with `apksigner` (debug APK builds are disabled).
- Release signing decodes `KEYSTORE_BASE64` into `$RUNNER_TEMP/aurox-release.jks` with `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD`, and removes the temporary keystore in `if: always()`.

## Status & Licensing

- Automated CI builds and protocol/JNI simulation tests are maintained in CI; physical Auroxin v2.1 hardware verification and any written commercial permissions remain separate steps.
- Keep clean-room code separate from upstream Auroxin materials (`Auroxin/N64xCart-Dumper`, which uses a non-commercial project license) and preserve upstream notices for `pico-sdk`, `TinyUSB`, and `Shizuku-API`.
