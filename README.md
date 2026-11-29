# pico-aurox-cart-cfw

Custom firmware (RP2040 / Raspberry Pi Pico SDK + TinyUSB) and Android companion APK workflow targeted at the **Auroxin v2.1** N64 cartridge dumper board layout (distinct from DreamDumper64).

## Key Design Rules
- **No-Cart Safe Boot:** Enumerates cleanly over USB even when no cartridge is seated (`CART_STATE_NONE`).
- **Default-Locked `/WE`:** Write enable (`GPIO 18`) stays high-impedance / locked by default until explicitly armed.
- **UF2-to-APK Pipeline:** GitHub Actions compiles the RP2040 `.uf2` firmware, stages it into `android/app/src/main/assets/`, and builds the Android APK.
- **Licensing Hygiene:** Clean-room firmware and Android companion code stay separate from Auroxin's non-commercial hardware/project license while retaining upstream BSD/MIT notices (`pico-sdk`, `TinyUSB`, `Shizuku-API`).
