#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "hardware/gpio.h"
#include "pico/bootrom.h"
#include "pico/time.h"
#include "tusb.h"
#include "protocol.h"
#include "protocol_handler.h"
#include "bus_n64.h"

/* Simulated RP2040 GPIO + N64 Cartridge Bus (ROM + SRAM + CFI Flash) + TinyUSB Vendor FIFOs */
static uint8_t  s_gpio_dir[30];
static uint8_t  s_gpio_out[30];
static uint8_t  s_gpio_pullup[30];
static uint32_t s_latched_addr = 0u;
static uint16_t s_latched_hi = 0u;
static bool     s_rd_low = false;

static bool     s_cart_present = false;
static bool     s_cart_is_writable_flash = false;
static bool     s_cfi_query_mode = false;
static uint8_t  s_sim_rom[65536];
static uint8_t  s_sim_sram[32768];

static bool     s_bootsel_triggered = false;
static uint32_t s_bootsel_usb_mask = 0u;
static uint32_t s_bootsel_iface_mask = 0u;

static uint8_t  s_host_to_dev[8192];
static size_t   s_host_to_dev_len = 0u;
static uint8_t  s_dev_to_host[8192];
static size_t   s_dev_to_host_len = 0u;

void gpio_init(unsigned int gpio) {
  if (gpio < 30u) {
    s_gpio_dir[gpio] = GPIO_IN;
    s_gpio_out[gpio] = 0u;
  }
}

void gpio_set_dir(unsigned int gpio, bool out) {
  if (gpio < 30u) {
    s_gpio_dir[gpio] = out ? GPIO_OUT : GPIO_IN;
  }
}

void gpio_put(unsigned int gpio, bool value) {
  if (gpio < 30u) {
    uint8_t prev = s_gpio_out[gpio];
    if (gpio == N64P_WE_GPIO && s_gpio_dir[N64P_WE_GPIO] == GPIO_OUT && prev == 1u && !value) {
      uint16_t wval = 0u;
      for (unsigned int p = 0u; p < 16u; ++p) {
        if (s_gpio_out[p]) wval |= (uint16_t)(1u << p);
      }
      if (s_cart_present) {
        if (s_cart_is_writable_flash && (wval == 0x0098u)) {
          s_cfi_query_mode = true;
        } else if (s_cart_is_writable_flash && (wval == 0x00F0u || wval == 0x00FFu)) {
          s_cfi_query_mode = false;
        } else if (s_latched_addr >= 0x10000000u && (s_latched_addr - 0x10000000u + 1u) < sizeof(s_sim_rom)) {
          uint32_t off = s_latched_addr - 0x10000000u;
          s_sim_rom[off] = (uint8_t)(wval >> 8);
          s_sim_rom[off + 1u] = (uint8_t)(wval & 0xFFu);
        } else if (s_latched_addr >= 0x08000000u && (s_latched_addr - 0x08000000u + 1u) < sizeof(s_sim_sram)) {
          uint32_t off = s_latched_addr - 0x08000000u;
          s_sim_sram[off] = (uint8_t)(wval >> 8);
          s_sim_sram[off + 1u] = (uint8_t)(wval & 0xFFu);
        }
      }
    }
    s_gpio_out[gpio] = value ? 1u : 0u;

    /* Emulate 74LVC16373 transparent address latches on ALEH (28) and ALEL (17) */
    uint16_t ad = 0u;
    for (unsigned int p = 0u; p < 16u; ++p) {
      if (s_gpio_out[p]) ad |= (uint16_t)(1u << p);
    }
    if (gpio == 28u && prev == 1u && !value) {
      s_latched_hi = ad;
    } else if (gpio == 17u && prev == 1u && !value) {
      s_latched_addr = (((uint32_t)s_latched_hi) << 16) | (uint32_t)ad;
    } else if (gpio == 19u) {
      s_rd_low = !value;
    }
  }
}

void gpio_pull_up(unsigned int gpio) {
  if (gpio < 30u) s_gpio_pullup[gpio] = 1u;
}

void gpio_disable_pulls(unsigned int gpio) {
  if (gpio < 30u) s_gpio_pullup[gpio] = 0u;
}

void gpio_put_masked(uint32_t mask, uint32_t value) {
  for (unsigned int p = 0u; p < 30u; ++p) {
    if (mask & (1u << p)) {
      s_gpio_out[p] = (value & (1u << p)) ? 1u : 0u;
    }
  }
}

uint32_t gpio_get_all(void) {
  uint32_t pins = 0u;
  for (unsigned int p = 16u; p < 30u; ++p) {
    if (s_gpio_out[p]) pins |= (1u << p);
  }
  if (s_rd_low) {
    if (!s_cart_present) {
      pins |= (s_latched_addr & 0xFFFFu);
    } else if (s_cart_is_writable_flash && s_cfi_query_mode && s_latched_addr >= 0x10000020u && s_latched_addr <= 0x10000060u) {
      uint16_t cfi_word = 0xFFFFu;
      switch (s_latched_addr) {
        case 0x10000020u: cfi_word = 'Q'; break;
        case 0x10000022u: cfi_word = 'R'; break;
        case 0x10000024u: cfi_word = 'Y'; break;
        case 0x1000004Eu: cfi_word = 25u; break;  /* 2^25 = 32 MB flash */
        case 0x10000054u: cfi_word = 8u;  break;  /* 2^8 = 256 B write buffer */
        case 0x1000005Au: cfi_word = 0x00u; break;
        case 0x1000005Cu: cfi_word = 0x01u; break;
        case 0x1000005Eu: cfi_word = 0x00u; break;
        case 0x10000060u: cfi_word = 0x02u; break; /* 512 * 256 = 128 KB erase block */
        default: break;
      }
      pins |= (uint32_t)cfi_word;
    } else if (s_latched_addr >= 0x10000000u && (s_latched_addr - 0x10000000u + 1u) < sizeof(s_sim_rom)) {
      uint32_t off = s_latched_addr - 0x10000000u;
      uint16_t word_be = (uint16_t)(((uint16_t)s_sim_rom[off] << 8) | (uint16_t)s_sim_rom[off + 1u]);
      pins |= (uint32_t)word_be;
    } else if (s_latched_addr >= 0x08000000u && (s_latched_addr - 0x08000000u + 1u) < sizeof(s_sim_sram)) {
      uint32_t off = s_latched_addr - 0x08000000u;
      uint16_t word_be = (uint16_t)(((uint16_t)s_sim_sram[off] << 8) | (uint16_t)s_sim_sram[off + 1u]);
      pins |= (uint32_t)word_be;
    }
  }
  return pins;
}

void busy_wait_us(uint64_t delay_us) { (void)delay_us; }
void busy_wait_ms(uint32_t delay_ms) { (void)delay_ms; }

void reset_usb_boot(uint32_t usb_activity_gpio_pin_mask, uint32_t disable_interface_mask) {
  s_bootsel_triggered = true;
  s_bootsel_usb_mask = usb_activity_gpio_pin_mask;
  s_bootsel_iface_mask = disable_interface_mask;
}

void tud_task(void) {}
bool tud_vendor_mounted(void) { return true; }
uint32_t tud_vendor_available(void) { return (uint32_t)s_host_to_dev_len; }

uint32_t tud_vendor_read(void *buffer, uint32_t bufsize) {
  uint32_t n = (bufsize < (uint32_t)s_host_to_dev_len) ? bufsize : (uint32_t)s_host_to_dev_len;
  if (n > 0u) {
    memcpy(buffer, s_host_to_dev, n);
    memmove(s_host_to_dev, s_host_to_dev + n, s_host_to_dev_len - n);
    s_host_to_dev_len -= n;
  }
  return n;
}

uint32_t tud_vendor_write_available(void) {
  return (uint32_t)(sizeof(s_dev_to_host) - s_dev_to_host_len);
}

uint32_t tud_vendor_write(void const *buffer, uint32_t bufsize) {
  uint32_t avail = tud_vendor_write_available();
  uint32_t n = (bufsize < avail) ? bufsize : avail;
  if (n > 0u) {
    memcpy(s_dev_to_host + s_dev_to_host_len, buffer, n);
    s_dev_to_host_len += n;
  }
  return n;
}

uint32_t tud_vendor_write_flush(void) { return (uint32_t)s_dev_to_host_len; }

static uint32_t crc32_ieee(const uint8_t *data, size_t len) {
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0u; i < len; ++i) {
    crc ^= (uint32_t)data[i];
    for (int b = 0; b < 8; ++b) {
      crc = (crc & 1u) ? ((crc >> 1) ^ 0xEDB88320u) : (crc >> 1);
    }
  }
  return crc ^ 0xFFFFFFFFu;
}

static size_t exchange_frame(proto_state_t *st, uint32_t now_ms,
                             uint8_t cmd, uint16_t seq,
                             const void *payload, uint32_t payload_len,
                             uint8_t *out_rsp, size_t out_cap) {
  n64p_pkt_hdr_t hdr;
  hdr.magic = N64P_MAGIC;
  hdr.version = N64P_VERSION;
  hdr.cmd = cmd;
  hdr.seq = seq;
  hdr.payload_len = payload_len;
  hdr.crc32 = crc32_ieee((const uint8_t *)(payload ? payload : ""), payload_len);

  s_host_to_dev_len = 0u;
  s_dev_to_host_len = 0u;
  memcpy(s_host_to_dev, &hdr, sizeof(hdr));
  s_host_to_dev_len = sizeof(hdr);
  if (payload != NULL && payload_len > 0u) {
    memcpy(s_host_to_dev + s_host_to_dev_len, payload, payload_len);
    s_host_to_dev_len += payload_len;
  }

  proto_task(st, now_ms);

  assert(s_dev_to_host_len >= sizeof(n64p_pkt_hdr_t) + 1u);
  assert(s_dev_to_host_len <= out_cap);
  memcpy(out_rsp, s_dev_to_host, s_dev_to_host_len);

  n64p_pkt_hdr_t rsp_hdr;
  memcpy(&rsp_hdr, out_rsp, sizeof(rsp_hdr));
  assert(rsp_hdr.magic == N64P_MAGIC);
  assert(rsp_hdr.cmd == cmd);
  assert(rsp_hdr.seq == seq);
  assert(rsp_hdr.crc32 == crc32_ieee(out_rsp + sizeof(rsp_hdr), rsp_hdr.payload_len));
  return s_dev_to_host_len;
}

int main(void) {
  memset(s_sim_rom, 0, sizeof(s_sim_rom));
  memset(s_sim_sram, 0xFF, sizeof(s_sim_sram));
  s_sim_rom[0] = 0x80u; s_sim_rom[1] = 0x37u; s_sim_rom[2] = 0x12u; s_sim_rom[3] = 0x40u;
  memcpy(s_sim_rom + 0x20, "SUPER MARIO 64      ", 20u);
  memcpy(s_sim_rom + 0x3B, "NSME", 4u);
  for (size_t i = 0x40u; i < 4096u; ++i) {
    s_sim_rom[i] = (uint8_t)((i * 13u + 0x5Au) & 0xFFu);
  }
  memcpy(s_sim_sram, "MARIO64_SAVE_SLOT_A", 19u);

  proto_state_t st;
  proto_init(&st, 100u);

  /* 1. Verify /WE (GPIO 18) is locked at boot with empty slot */
  assert(s_gpio_dir[N64P_WE_GPIO] == GPIO_IN);
  assert(s_gpio_pullup[N64P_WE_GPIO] == 1u);

  uint8_t rsp[512];
  size_t rlen = exchange_frame(&st, 110u, CMD_GET_INFO, 1u, NULL, 0u, rsp, sizeof(rsp));
  assert(rlen == sizeof(n64p_pkt_hdr_t) + 1u + sizeof(n64p_info_rsp_t));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  n64p_info_rsp_t info;
  memcpy(&info, rsp + sizeof(n64p_pkt_hdr_t) + 1u, sizeof(info));
  assert(info.hw_rev == 21u);
  assert(info.cart_state == CART_STATE_NONE);
  assert(info.we_armed == WRITE_LOCK_LOCKED);
  printf("[fw-sim] 1/8 Empty slot boot & /WE (GPIO 18) pull-up lock verified.\n");

  /* 2. Seat Original Nintendo Mask ROM -> Verify Original + Save Region Read */
  s_cart_present = true;
  s_cart_is_writable_flash = false;
  rlen = exchange_frame(&st, 120u, CMD_VERIFY_ORIGINAL, 2u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  n64p_verify_rsp_t vrsp;
  memcpy(&vrsp, rsp + sizeof(n64p_pkt_hdr_t) + 1u, sizeof(vrsp));
  assert(vrsp.cart_state == CART_STATE_IDENTIFIED);
  assert(vrsp.is_original_maskrom == 1u);
  assert(vrsp.cfi_detected == 0u);
  assert(vrsp.header_word0 == 0x80371240u);
  assert(vrsp.header_crc32 == crc32_ieee(s_sim_rom, 64u));

  n64p_read_range_req_t sreq = {1u, {0u, 0u, 0u}, 0u, 64u};
  rlen = exchange_frame(&st, 125u, CMD_READ_RANGE, 3u, &sreq, sizeof(sreq), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, "MARIO64_SAVE_SLOT_A", 19u) == 0);
  printf("[fw-sim] 2/8 Original Mask ROM (NSME) + on-cart SRAM save read verified.\n");

  /* 3. Swap to Writable CFI Flash Repro -> Verify CFI QRY detection */
  s_cart_is_writable_flash = true;
  rlen = exchange_frame(&st, 130u, CMD_PROBE_FLASH, 4u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  n64p_flash_probe_rsp_t frsp;
  memcpy(&frsp, rsp + sizeof(n64p_pkt_hdr_t) + 1u, sizeof(frsp));
  assert(frsp.cfi_present == 1u);
  assert(frsp.cfi_id_bytes[0] == 'Q' && frsp.cfi_id_bytes[1] == 'R' && frsp.cfi_id_bytes[2] == 'Y');
  assert(frsp.capacity_bytes == (32u * 1024u * 1024u));
  printf("[fw-sim] 3/8 Writable CFI Flash Repro (QRY, 32 MB) detection verified.\n");

  /* 4. Read 224B ROM range over latched AD0-AD15 */
  n64p_read_range_req_t rreq = {0u, {0u, 0u, 0u}, 0u, 224u};
  rlen = exchange_frame(&st, 140u, CMD_READ_RANGE, 5u, &rreq, sizeof(rreq), rsp, sizeof(rsp));
  assert(rlen == sizeof(n64p_pkt_hdr_t) + 1u + 224u);
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, s_sim_rom, 224u) == 0);
  printf("[fw-sim] 4/8 224B ROM Read-Range over latched AD0-AD15 verified.\n");

  /* 5. Reject erase/write while locked, arm with magic + cart CRC, then auto-disarm on timeout */
  n64p_erase_block_req_t dummy_ereq = {0u, {0u, 0u, 0u}, 0x200u, 16u};
  rlen = exchange_frame(&st, 150u, CMD_ERASE_BLOCK, 6u, &dummy_ereq, sizeof(dummy_ereq), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_ERR_LOCKED);
  assert(s_gpio_dir[N64P_WE_GPIO] == GPIO_IN);

  n64p_arm_write_req_t areq = {N64P_ARM_MAGIC, vrsp.header_crc32, 5000u};
  rlen = exchange_frame(&st, 160u, CMD_ARM_WRITE, 7u, &areq, sizeof(areq), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(s_gpio_dir[N64P_WE_GPIO] == GPIO_OUT);

  proto_tick(&st, 5200u);
  assert(st.we_armed == WRITE_LOCK_LOCKED);
  assert(s_gpio_dir[N64P_WE_GPIO] == GPIO_IN);
  assert(s_gpio_pullup[N64P_WE_GPIO] == 1u);
  printf("[fw-sim] 5/8 Write-lock rejection, CMD_ARM_WRITE, and auto-disarm timeout verified.\n");

  /* 6. USB disconnect immediately locks /WE */
  rlen = exchange_frame(&st, 5300u, CMD_ARM_WRITE, 8u, &areq, sizeof(areq), rsp, sizeof(rsp));
  assert(s_gpio_dir[N64P_WE_GPIO] == GPIO_OUT);
  proto_on_usb_disconnect(&st);
  assert(st.we_armed == WRITE_LOCK_LOCKED);
  assert(s_gpio_dir[N64P_WE_GPIO] == GPIO_IN);
  printf("[fw-sim] 6/8 USB disconnect immediate /WE fail-safe verified.\n");

  /* 7. CMD_REBOOT_BOOTSEL (0x7F) enters ROM bootloader for factory/CFW UF2 swap */
  rlen = exchange_frame(&st, 5400u, CMD_REBOOT_BOOTSEL, 9u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(s_bootsel_triggered == true);
  assert(s_bootsel_usb_mask == 0u && s_bootsel_iface_mask == 0u);
  printf("[fw-sim] 7/8 CMD_REBOOT_BOOTSEL (0x7F) ROM bootloader entry verified.\n");

  /* 8. Armed ROM & Save write + read-back verification */
  st.cart_state = CART_STATE_IDENTIFIED;
  st.header_crc32 = vrsp.header_crc32;
  n64p_arm_write_req_t armed_req = {N64P_ARM_MAGIC, vrsp.header_crc32, 8000u};
  rlen = exchange_frame(&st, 5600u, CMD_ARM_WRITE, 10u, &armed_req, sizeof(armed_req), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);

  n64p_erase_block_req_t ereq = {0u, {0u, 0u, 0u}, 0x200u, 8u};
  rlen = exchange_frame(&st, 5610u, CMD_ERASE_BLOCK, 11u, &ereq, sizeof(ereq), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);

  uint8_t wbuf[sizeof(n64p_write_buf_hdr_t) + 6u];
  n64p_write_buf_hdr_t whdr = {0u, {0u, 0u, 0u}, 0x200u, 6u};
  uint8_t wdata[6u] = {0xA1u, 0xB2u, 0xC3u, 0xD4u, 0xE5u, 0xF6u};
  memcpy(wbuf, &whdr, sizeof(whdr));
  memcpy(wbuf + sizeof(whdr), wdata, sizeof(wdata));
  rlen = exchange_frame(&st, 5620u, CMD_WRITE_BUF, 12u, wbuf, sizeof(wbuf), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);

  n64p_read_range_req_t chk_req = {0u, {0u, 0u, 0u}, 0x200u, 6u};
  rlen = exchange_frame(&st, 5630u, CMD_READ_RANGE, 13u, &chk_req, sizeof(chk_req), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, wdata, sizeof(wdata)) == 0);
  printf("[fw-sim] 8/8 Armed CMD_ERASE_BLOCK, CMD_WRITE_BUF, and read-back verified.\n");
  return 0;
}
