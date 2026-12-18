# pico-aurox-cart-cfw

Custom RP2040 firmware (Raspberry Pi Pico SDK + TinyUSB) and Android companion app (standard Android `UsbManager` + C++ JNI) targeted at the **Auroxin v2.1** N64 cartridge dumper board layout.

## Key Design & Safety Rules
- **Standard Android USB (No Root):** Uses Android's built-in `UsbManager` API directly over USB-C OTG—no Developer Options or Wireless Debugging needed.
- **No-Cart Safe Boot:** Enumerates cleanly over USB even when no cartridge is seated (`CART_STATE_NONE`).
- **Vendor USB Mode:** Uses `CFG_TUD_VENDOR = 1` and `CFG_TUD_MSC = 0` by default to avoid OS mass-storage auto-mounts and stray `LOST.DIR` writes.
- **Default-Locked `/WE`:** Write enable (GPIO 18) stays high-impedance / locked by default (`GPIO_IN` + pull-up) until explicitly armed via two-step confirmation, backup/hash checks, and `CMD_ARM_WRITE` (with auto-disarm on timeout, reset, or disconnect).
- **UF2-to-APK Pipeline:** GitHub Actions (`workflow_dispatch`) compiles the RP2040 `.uf2` firmware, stages it into `android/app/src/main/assets/`, builds the signed Android APK, and runs protocol/JNI simulation checks.
- **Licensing Hygiene:** Clean-room firmware and Android companion code stay separate from Auroxin's non-commercial hardware/project license while retaining required upstream notices (`pico-sdk`, TinyUSB, and other referenced projects).

## Repository Layout
- `shared/include/protocol.h` — Shared `"N64P"` binary packet protocol, command IDs, and state/lock definitions.
- `firmware/` — Clean-room RP2040 CMake + TinyUSB firmware (`main.c`, `bus_n64.[ch]`, `protocol_handler.[ch]`, `usb_descriptors.c`, `tusb_config.h`).
- `android/` — Android app (`MainActivity.kt`, `UsbSessionManager.kt`, `WriteGuardManager.kt`, `Uf2AssetManager.kt`, and C++ `usbdevfs` JNI in `cpp/n64p_jni.cpp`).
- `tests/sim/` — Hardware/protocol simulator (`fw_hw_sim.c`), JNI/BOOTSEL E2E harness (`jni_e2e_harness.cpp`), test runners, and mock SDK headers.
- `.github/workflows/` — Manual-trigger CI workflows (`build-uf2-and-apk.yml`, `simulate-e2e.yml`, `publish-release.yml`, `deploy-pages.yml`).

## Status & Hardware Notes
- CI builds `custom_dumper.uf2` and the Android APK and runs simulation checks on manual trigger; any written commercial permissions remain separate prerequisites before commercial use.
