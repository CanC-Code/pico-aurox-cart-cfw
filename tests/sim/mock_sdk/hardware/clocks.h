#pragma once
#include <stdint.h>
enum { clk_sys = 0 };
static inline uint32_t clock_get_hz(int clk_index) {
  (void)clk_index;
  return 125000000u;
}
