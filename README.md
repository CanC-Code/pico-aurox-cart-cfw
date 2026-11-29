# pico-aurox-cart-cfw

Custom firmware (RP2040 / Raspberry Pi Pico SDK + TinyUSB) and Android companion APK workflow targeted at the **Auroxin v2.1** N64 cartridge dumper board layout (distinct from DreamDumper64)[span_2](start_span)[span_2](end_span)[span_3](start_span)[span_3](end_span).

## Key Design Rules
- **No-Cart Safe Boot:** Enumerates cleanly over USB even when no cartridge is seated (`CART_STATE_NONE`)[span_4](start_span)[span_4](end_span)[span_5](start_span)[span_5](end_span).
- **Default-Locked `/WE`:** Write enable (`GPIO 18`) stays high-impedance / locked by default until explicitly armed[span_6](start_span)[span_6](end_span)[span_7](start_span)[span_7](end_span).
- **UF2-to-APK Pipeline:** GitHub Actions compiles the RP2040 `.uf2` firmware, stages it into `android/app/src/main/assets/`, and builds the Android APK[span_8](start_span)[span_8](end_span)[span_9](start_span)[span_9](end_span).
- **Licensing Hygiene:** Clean-room firmware and Android companion code stay separate from Auroxin's non-commercial hardware/project license while retaining upstream BSD/MIT notices (`pico-sdk`, `TinyUSB`, `Shizuku-API`)[span_10](start_span)[span_10](end_span)[span_11](start_span)[span_11](end_span).
