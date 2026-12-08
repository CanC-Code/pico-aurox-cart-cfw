#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "protocol.h"

#ifdef __cplusplus
extern "C" {
#endif

#define N64P_WRITE_BUF_MAX_BYTES 256u

enum {
  N64P_REGION_ROM      = 0u,
  N64P_REGION_SRAM     = 1u,
  N64P_REGION_EEPROM   = 2u,
  N64P_REGION_FLASHRAM = 3u,
};

enum {
  N64P_SAVE_NONE        = 0u,
  N64P_SAVE_EEPROM_4K   = 1u,
  N64P_SAVE_EEPROM_16K  = 2u,
  N64P_SAVE_SRAM_32K    = 3u,
  N64P_SAVE_FLASHRAM_1M = 4u,
};

typedef struct __attribute__((packed)) n64p_verify_rsp_s {
  uint8_t  cart_state;
  uint8_t  is_original_maskrom;
  uint8_t  cfi_detected;
  uint8_t  save_type_hint;
  uint32_t header_word0;
  uint32_t header_crc32;
  uint32_t cic_crc32;
} n64p_verify_rsp_t;

typedef struct __attribute__((packed)) n64p_flash_probe_rsp_s {
  uint8_t  cfi_present;
  uint8_t  cfi_id_bytes[3];
  uint32_t capacity_bytes;
  uint32_t erase_block_bytes;
  uint32_t write_buf_bytes;
  uint8_t  protected_sectors;
  uint8_t  read_array_restored;
  uint16_t reserved;
} n64p_flash_probe_rsp_t;

typedef struct __attribute__((packed)) n64p_read_range_req_s {
  uint8_t  region; /* 0 = ROM, 1 = SRAM, 2 = EEPROM, 3 = FlashRAM */
  uint8_t  reserved[3];
  uint32_t offset;
  uint32_t length;
} n64p_read_range_req_t;

typedef struct __attribute__((packed)) n64p_erase_block_req_s {
  uint8_t  region; /* 0 = ROM, 1 = SRAM, 2 = EEPROM, 3 = FlashRAM */
  uint8_t  reserved[3];
  uint32_t block_offset;
  uint32_t block_size;
} n64p_erase_block_req_t;

typedef struct __attribute__((packed)) n64p_write_buf_hdr_s {
  uint8_t  region; /* 0 = ROM, 1 = SRAM, 2 = EEPROM, 3 = FlashRAM */
  uint8_t  reserved[3];
  uint32_t offset;
  uint32_t length;
} n64p_write_buf_hdr_t;

void bus_n64_init_safe(void);
void bus_n64_probe_cart_state(uint8_t *out_cart_state,
                              uint32_t *out_header_word0,
                              uint32_t *out_header_crc32);
uint8_t bus_n64_verify_original(n64p_verify_rsp_t *out_rsp);
uint8_t bus_n64_probe_flash(n64p_flash_probe_rsp_t *out_rsp);
uint8_t bus_n64_read_range(uint8_t region, uint32_t offset,
                           uint8_t *dst, uint16_t len, uint16_t *out_len);
uint8_t bus_n64_erase_block(bool we_armed, uint8_t region,
                            uint32_t block_offset, uint32_t block_size);
uint8_t bus_n64_write_buf(bool we_armed, uint8_t region,
                          uint32_t offset, const uint8_t *src, uint16_t len);

#ifdef __cplusplus
}
#endif
