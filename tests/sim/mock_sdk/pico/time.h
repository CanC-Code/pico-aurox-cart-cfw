#pragma once
#include <stdint.h>

void busy_wait_us(uint64_t delay_us);
void busy_wait_us_32(uint32_t delay_us);
void busy_wait_ms(uint32_t delay_ms);
void busy_wait_at_least_cycles(uint64_t minimum_cycles);
