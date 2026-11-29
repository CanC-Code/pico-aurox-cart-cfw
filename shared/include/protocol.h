#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define N64P_MAGIC            0x4E363450u /* "N64P" */
#define N64P_VERSION          1u
#define N64P_ARM_MAGIC        0x4E363457u /* "N64W" */
#define N64P_MAX_PAYLOAD      4096u
#define N64P_DEFAULT_ARM_MS   10000u

#define N64P_WE_GPIO          18u
#define N64P_LED_GPIO         26u

typedef enum n64p_cmd_e {
  CMD_GET_INFO        = 0x01u,
  CMD_VERIFY_ORIGINAL = 0x02u,
  CMD_PROBE_FLASH     = 0x03u,
  CMD_READ_RANGE      = 0x04u,
  CMD_ARM_WRITE       = 0x10u,
  CMD_DISARM_WRITE    = 0x11u,
  CMD_ERASE_BLOCK     = 0x12u,
  CMD_WRITE_BUF       = 0x13u,
  CMD_REBOOT_BOOTSEL  = 0x7Fu
} n64p_cmd_t;

typedef enum n64p_status_e {
  STATUS_OK           = 0x00u,
  STATUS_ERR_BAD_REQ  = 0x01u,
  STATUS_ERR_LOCKED   = 0x02u,
  STATUS_ERR_CRC_MISM = 0x03u,
  STATUS_ERR_NO_CART  = 0x04u,
  STATUS_ERR_HW_FAIL  = 0x05u
} n64p_status_t;

typedef enum n64p_cart_state_e {
  CART_STATE_NONE       = 0u,
  CART_STATE_UNREADABLE = 1u,
  CART_STATE_IDENTIFIED = 2u
} n64p_cart_state_t;

typedef enum n64p_write_lock_e {
  WRITE_LOCK_LOCKED = 0u,
  WRITE_LOCK_ARMED  = 1u
} n64p_write_lock_t;

typedef struct __attribute__((packed)) n64p_pkt_hdr_s {
  uint32_t magic;
  uint8_t  version;
  uint8_t  cmd;
  uint16_t seq;
  uint32_t payload_len;
  uint32_t crc32;
} n64p_pkt_hdr_t;

typedef struct __attribute__((packed)) n64p_arm_write_req_s {
  uint32_t arm_magic;
  uint32_t expected_header_crc32;
  uint32_t timeout_ms;
} n64p_arm_write_req_t;

typedef struct __attribute__((packed)) n64p_info_rsp_s {
  uint8_t  fw_major;
  uint8_t  fw_minor;
  uint8_t  fw_patch;
  uint8_t  hw_rev;
  uint8_t  cart_state;
  uint8_t  we_armed;
  uint16_t reserved;
  uint32_t header_word0;
  uint32_t header_crc32;
} n64p_info_rsp_t;

#ifdef __cplusplus
}
#endif
