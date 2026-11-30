#pragma once
#include <stdbool.h>
#include <stdint.h>

void tud_task(void);
bool tud_vendor_mounted(void);
uint32_t tud_vendor_available(void);
uint32_t tud_vendor_read(void *buffer, uint32_t bufsize);
uint32_t tud_vendor_write_available(void);
uint32_t tud_vendor_write(void const *buffer, uint32_t bufsize);
uint32_t tud_vendor_write_flush(void);
