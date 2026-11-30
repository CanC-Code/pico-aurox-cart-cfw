#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "protocol.h"

/* Stubbed Pico SDK & hardware state backing firmware/src/protocol_handler.c & bus_n64.c */
static uint8_t s_gpio_dir[30];
static uint8_t s_gpio_out[30];
static uint8_t s_gpio_pullup[30];
static bool s_bootsel_triggered = false;
static uint32_t s_bootsel_usb_mask = 0;
static uint32_t s_bootsel_iface_mask = 0;
static uint64_t s_now_us = 1000000ULL;

/* Simulated N64 cartridge ROM + CFI flash state */
static bool s_cart_present = false;
static uint8_t s_sim_rom[65536];

void gpio_init(unsigned int gpio) {
  if (gpio < 30u) {
    s_gpio_dir[gpio] = 0u;
    s_gpio_out[gpio] = 0u;
  }
}

void gpio_set_dir(unsigned int gpio, bool out) {
  if (gpio < 30u) {
    s_gpio_dir[gpio] = out ? 1u : 0u;
  }
}

void gpio_put(unsigned int gpio, bool value) {
  if (gpio < 30u) {
    s_gpio_out[gpio] = value ? 1u : 0u;
  }
}

void gpio_pull_up(unsigned int gpio) {
  if (gpio < 30u) {
    s_gpio_pullup[gpio] = 1u;
  }
}

void sleep_us(uint64_t us) {
  s_now_us += us;
}

uint64_t time_us_64(void) {
  return s_now_us;
}

void reset_usb_boot(uint32_t usb_activity_gpio_pin_mask, uint32_t disable_interface_mask) {
  s_bootsel_triggered = true;
  s_bootsel_usb_mask = usb_activity_gpio_pin_mask;
  s_bootsel_iface_mask = disable_interface_mask;
}

/* Override bus_n64 functions or link directly if bus_n64 uses gpio/pio */
extern void protocol_init(void);
extern void protocol_tick(void);
extern size_t protocol_handle_frame(const uint8_t *rx, size_t rx_len, uint8_t *tx, size_t tx_cap);

static uint32_t crc32_compute(const uint8_t *data, size_t len) {
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0; i < len; ++i) {
    crc ^= data[i];
    for (int b = 0; b < 8; ++b) {
      crc = (crc & 1u) ? ((crc >> 1) ^ 0xEDB88320u) : (crc >> 1);
    }
  }
  return ~crc;
}

static size_t build_req(uint8_t *buf, uint8_t cmd, uint32_t seq, const uint8_t *payload, uint16_t plen) {
  n64p_header_t hdr;
  hdr.magic = N64P_MAGIC;
  hdr.version = N64P_VERSION;
  hdr.cmd = cmd;
  hdr.payload_len = plen;
  hdr.seq = seq;
  hdr.payload_crc32 = (plen > 0 && payload != NULL) ? crc32_compute(payload, plen) : crc32_compute((const uint8_t *)"", 0);
  memcpy(buf, &hdr, sizeof(hdr));
  if (plen > 0 && payload != NULL) {
    memcpy(buf + sizeof(hdr), payload, plen);
  }
  return sizeof(hdr) + plen;
}

/* Hardware bus hooks expected by protocol_handler.c */
void bus_n64_init(void) {
  gpio_init(N64P_WE_GPIO);
  gpio_set_dir(N64P_WE_GPIO, false);
  gpio_pull_up(N64P_WE_GPIO);
}

void bus_n64_set_we_armed(bool armed) {
  if (armed) {
    gpio_set_dir(N64P_WE_GPIO, true);
    gpio_put(N64P_WE_GPIO, true);
  } else {
    gpio_set_dir(N64P_WE_GPIO, false);
    gpio_pull_up(N64P_WE_GPIO);
  }
}

uint8_t bus_n64_detect_cart(uint32_t *out_header_crc32) {
  if (!s_cart_present) {
    if (out_header_crc32) *out_header_crc32 = 0u;
    return CART_STATE_NONE;
  }
  if (out_header_crc32) {
    *out_header_crc32 = crc32_compute(s_sim_rom, 64u);
  }
  return CART_STATE_IDENTIFIED;
}

bool bus_n64_verify_original(uint8_t *out_cart_state, uint8_t *out_is_original, uint8_t *out_cfi_present, uint32_t *out_hdr_crc) {
  if (!s_cart_present) {
    if (out_cart_state) *out_cart_state = CART_STATE_NONE;
    if (out_is_original) *out_is_original = 0u;
    if (out_cfi_present) *out_cfi_present = 0u;
    if (out_hdr_crc) *out_hdr_crc = 0u;
    return false;
  }
  if (out_cart_state) *out_cart_state = CART_STATE_IDENTIFIED;
  if (out_is_original) *out_is_original = 1u;
  if (out_cfi_present) *out_cfi_present = 1u;
  if (out_hdr_crc) *out_hdr_crc = crc32_compute(s_sim_rom, 64u);
  return true;
}

bool bus_n64_probe_flash(uint8_t *out_cfi_present, uint32_t *out_capacity_bytes, uint32_t *out_block_bytes, uint8_t out_extra[8]) {
  if (!s_cart_present) {
    if (out_cfi_present) *out_cfi_present = 0u;
    if (out_capacity_bytes) *out_capacity_bytes = 0u;
    if (out_block_bytes) *out_block_bytes = 0u;
    if (out_extra) memset(out_extra, 0, 8u);
    return false;
  }
  if (out_cfi_present) *out_cfi_present = 1u;
  if (out_capacity_bytes) *out_capacity_bytes = 64u * 1024u * 1024u;
  if (out_block_bytes) *out_block_bytes = 128u * 1024u;
  if (out_extra) {
    uint8_t jedec[8] = {0x01u, 0x7Eu, 0x22u, 0x01u, 0u, 0u, 0u, 0u};
    memcpy(out_extra, jedec, 8u);
  }
  return true;
}

bool bus_n64_read_range(uint8_t region, uint32_t offset, uint32_t length, uint8_t *out_buf) {
  (void)region;
  if (!s_cart_present || offset + length > sizeof(s_sim_rom)) {
    return false;
  }
  memcpy(out_buf, s_sim_rom + offset, length);
  return true;
}

bool bus_n64_erase_block(uint32_t offset) {
  if (!s_cart_present || s_gpio_dir[N64P_WE_GPIO] == 0u) {
    return false;
  }
  if (offset + 256u <= sizeof(s_sim_rom)) {
    memset(s_sim_rom + offset, 0xFF, 256u);
  }
  return true;
}

bool bus_n64_write_buf(uint32_t offset, const uint8_t *data, uint32_t length) {
  if (!s_cart_present || s_gpio_dir[N64P_WE_GPIO] == 0u || offset + length > sizeof(s_sim_rom)) {
    return false;
  }
  memcpy(s_sim_rom + offset, data, length);
  return true;
}

int main(void) {
  memset(s_sim_rom, 0, sizeof(s_sim_rom));
  s_sim_rom[0] = 0x80u; s_sim_rom[1] = 0x37u; s_sim_rom[2] = 0x12u; s_sim_rom[3] = 0x40u;
  memcpy(s_sim_rom + 0x20, "AUROX V2.1 SIM CART ", 20u);
  for (size_t i = 0x40; i < 4096u; ++i) {
    s_sim_rom[i] = (uint8_t)((i * 13u + 0x5Au) & 0xFFu);
  }

  protocol_init();

  /* 1. Verify /WE (GPIO 18) is locked (input + pull-up) at boot with no cart */
  assert(s_gpio_dir[N64P_WE_GPIO] == 0u);
  assert(s_gpio_pullup[N64P_WE_GPIO] == 1u);

  uint8_t rx[512];
  uint8_t tx[512];

  /* 2. CMD_GET_INFO with no cart */
  size_t n = build_req(rx, CMD_GET_INFO, 1u, NULL, 0u);
  size_t rlen = protocol_handle_frame(rx, n, tx, sizeof(tx));
  assert(rlen >= sizeof(n64p_header_t) + 17u);
  assert(tx[sizeof(n64p_header_t) + 0] == 0u);              /* status = OK */
  assert(tx[sizeof(n64p_header_t) + 4] == N64P_HW_REV_V2_1); /* hw_rev = 21 */
  assert(tx[sizeof(n64p_header_t) + 5] == CART_STATE_NONE);  /* cart_state = 0 */
  assert(tx[sizeof(n64p_header_t) + 6] == WRITE_LOCK_LOCKED);/* we_armed = 0 */
  printf("[fw-sim] 1/5 No-cart CMD_GET_INFO & /WE default lock verified.\n");

  /* 3. Seat N64 cart -> Verify Original, Probe CFI Flash, Read 224B Boot Block */
  s_cart_present = true;
  n = build_req(rx, CMD_VERIFY_ORIGINAL, 2u, NULL, 0u);
  rlen = protocol_handle_frame(rx, n, tx, sizeof(tx));
  assert(rlen >= sizeof(n64p_header_t) + 13u);
  assert(tx[sizeof(n64p_header_t) + 0] == 0u);
  assert(tx[sizeof(n64p_header_t) + 1] == CART_STATE_IDENTIFIED);
  assert(tx[sizeof(n64p_header_t) + 2] == 1u); /* is_original */
  assert(tx[sizeof(n64p_header_t) + 3] == 1u); /* cfi_present */

  n = build_req(rx, CMD_PROBE_FLASH, 3u, NULL, 0u);
  rlen = protocol_handle_frame(rx, n, tx, sizeof(tx));
  assert(rlen >= sizeof(n64p_header_t) + 21u);
  assert(tx[sizeof(n64p_header_t) + 0] == 0u);
  assert(tx[sizeof(n64p_header_t) + 1] == 1u);

  uint8_t read_req[12] = {0};
  uint32_t off = 0u, len = 224u;
  memcpy(read_req + 4, &off, 4u);
  memcpy(read_req + 8, &len, 4u);
  n = build_req(rx, CMD_READ_RANGE, 4u, read_req, sizeof(read_req));
  rlen = protocol_handle_frame(rx, n, tx, sizeof(tx));
  assert(rlen == sizeof(n64p_header_t) + 1u + 224u);
  assert(tx[sizeof(n64p_header_t) + 0] == 0u);
  assert(memcmp(tx + sizeof(n64p_header_t) + 1u, s_sim_rom, 224u) == 0);
  printf("[fw-sim] 2/5 Seated cart Verify, CFI Probe, and Read-Range verified.\n");

  /* 4. Reject write while disarmed, then Arm /WE with N64P_ARM_MAGIC + cart CRC, then Disarm */
  uint8_t erase_req[4] = {0};
  n = build_req(rx, CMD_ERASE_BLOCK, 5u, erase_req, sizeof(erase_req));
  rlen = protocol_handle_frame(rx, n, tx, sizeof(tx));
  assert(tx[sizeof(n64p_header_t) + 0] != 0u); /* Must reject while locked */
  assert(s_gpio_dir[N64P_WE_GPIO] == 0u);

  uint32_t arm_magic = N64P_ARM_MAGIC;
  uint32_t hdr_crc = crc32_compute(s_sim_rom, 64u);
  uint32_t timeout_ms = 5000u;
  uint8_t arm_req[12];
  memcpy(arm_req + 0, &arm_magic, 4u);
  memcpy(arm_req + 4, &hdr_crc, 4u);
  memcpy(arm_req + 8, &timeout_ms, 4u);
  n = build_req(rx, CMD_ARM_WRITE, 6u, arm_req, sizeof(arm_req));
  rlen = protocol_handle_frame(rx, n, tx, sizeof(tx));
  assert(tx[sizeof(n64p_header_t) + 0] == 0u);
  assert(s_gpio_dir[N64P_WE_GPIO] == 1u);

  /* Advance clock 6 seconds and verify protocol_tick() auto-disarms /WE */
  s_now_us += 6000000ULL;
  protocol_tick();
  assert(s_gpio_dir[N64P_WE_GPIO] == 0u);
  assert(s_gpio_pullup[N64P_WE_GPIO] == 1u);
  printf("[fw-sim] 3/5 /WE write-lock rejection, CMD_ARM_WRITE, and auto-disarm timeout verified.\n");

  /* 5. Verify CMD_REBOOT_BOOTSEL (0x7F) invokes ROM bootloader reset */
  n = build_req(rx, CMD_REBOOT_BOOTSEL, 7u, NULL, 0u);
  rlen = protocol_handle_frame(rx, n, tx, sizeof(tx));
  assert(tx[sizeof(n64p_header_t) + 0] == 0u);
  assert(s_bootsel_triggered == true);
  assert(s_bootsel_usb_mask == 0u && s_bootsel_iface_mask == 0u);
  printf("[fw-sim] 4/5 CMD_REBOOT_BOOTSEL (0x7F) ROM bootloader entry verified.\n");
  printf("[fw-sim] 5/5 ALL Auroxin v2.1 CFW protocol & hardware safety assertions passed!\n");
  return 0;
}
