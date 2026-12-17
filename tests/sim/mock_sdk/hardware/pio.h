#pragma once
#include <stdint.h>
#include <stdbool.h>

typedef struct { uint32_t dummy; } *PIO;
typedef struct { uint32_t dummy; } pio_sm_config;
typedef struct { const uint16_t *instructions; uint8_t length; int8_t origin; } pio_program_t;

static inline unsigned int pio_add_program(PIO pio, const pio_program_t *program) {
  (void)pio; (void)program; return 0u;
}
static inline void pio_sm_set_enabled(PIO pio, unsigned int sm, bool enabled) {
  (void)pio; (void)sm; (void)enabled;
}
static inline void pio_sm_clear_fifos(PIO pio, unsigned int sm) {
  (void)pio; (void)sm;
}
static inline void pio_sm_restart(PIO pio, unsigned int sm) {
  (void)pio; (void)sm;
}
