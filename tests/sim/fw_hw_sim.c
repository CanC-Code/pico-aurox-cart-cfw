#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "hardware/clocks.h"
#include "hardware/gpio.h"
#include "pico/bootrom.h"
#include "pico/time.h"
#include "tusb.h"
#include "protocol.h"
#include "protocol_handler.h"
#include "bus_n64.h"

/* Simulated RP2040 GPIO + N64 Cartridge Bus (ROM + SRAM + Joybus EEPROM + FlashRAM + CFI Flash) */
static uint8_t  s_gpio_dir[30];
static uint8_t  s_gpio_out[30];
static uint8_t  s_gpio_pullup[30];
static uint32_t s_latched_addr = 0u;
static uint16_t s_latched_hi = 0u;
static bool     s_rd_low = false;

static bool     s_cart_present = false;
static bool     s_cart_is_writable_flash = false;
static uint8_t  s_sim_rom[65536];
static uint8_t  s_sim_sram[32768];

/* Simulated Save Mode: 0=SRAM, 1=EEPROM_4K, 2=EEPROM_16K, 3=FLASHRAM */
static uint8_t  s_sim_save_mode = 0u;
static uint8_t  s_sim_eeprom[2048];
static uint8_t  s_sim_flashram[131072];
static uint8_t  s_sim_flashram_buf[128];
static uint32_t s_flashram_mode = 0xF0000000u;
static uint32_t s_flashram_erase_page = 0u;
static uint32_t s_flashram_write_page = 0u;
static uint32_t s_flashram_pending_op = 0u;
static uint16_t s_flashram_hi_word = 0u;

/* Joybus bit-stream emulation state on GPIO 24 */
static uint8_t  s_jb_tx_bits[256];
static size_t   s_jb_tx_count = 0u;
static size_t   s_jb_tx_idx = 0u;
static uint8_t  s_jb_rx_bytes[16];
static size_t   s_jb_rx_byte_cnt = 0u;
static uint8_t  s_jb_cur_byte = 0u;
static uint8_t  s_jb_cur_bit = 0u;
static uint8_t  s_jb_recv_phase = 0u;
static uint64_t s_jb_low_cycles = 0u;

static bool     s_bootsel_triggered = false;
static uint32_t s_bootsel_usb_mask = 0u;
static uint32_t s_bootsel_iface_mask = 0u;

static uint8_t  s_host_to_dev[8192];
static size_t   s_host_to_dev_len = 0u;
static uint8_t  s_dev_to_host[8192];
static size_t   s_dev_to_host_len = 0u;

static void jb_queue_response(const uint8_t *data, size_t len) {
  s_jb_tx_count = 0u;
  s_jb_tx_idx = 0u;
  s_jb_recv_phase = 0u;
  for (size_t i = 0u; i < len; ++i) {
    for (int b = 7; b >= 0; --b) {
      s_jb_tx_bits[s_jb_tx_count++] = (uint8_t)((data[i] >> b) & 1u);
    }
  }
  s_jb_tx_bits[s_jb_tx_count++] = 1u; /* Stop bit */
  s_jb_rx_byte_cnt = 0u;
  s_jb_cur_byte = 0u;
  s_jb_cur_bit = 0u;
  s_jb_low_cycles = 0u;
}

static void jb_on_host_command_complete(void) {
  if (s_jb_rx_byte_cnt == 0u || (s_sim_save_mode != 1u && s_sim_save_mode != 2u)) {
    s_jb_rx_byte_cnt = 0u;
    s_jb_cur_bit = 0u;
    s_jb_cur_byte = 0u;
    s_jb_low_cycles = 0u;
    return;
  }
  uint8_t cmd = s_jb_rx_bytes[0];
  if (cmd == 0x00u) {
    uint8_t id[3] = {0x00u, (s_sim_save_mode == 2u) ? 0xC0u : 0x80u, 0x00u};
    jb_queue_response(id, sizeof(id));
  } else if (cmd == 0x04u && s_jb_rx_byte_cnt >= 2u) {
    uint8_t blk = s_jb_rx_bytes[1];
    size_t off = (size_t)blk * 8u;
    if (off + 8u <= sizeof(s_sim_eeprom)) {
      jb_queue_response(&s_sim_eeprom[off], 8u);
    }
  } else if (cmd == 0x05u && s_jb_rx_byte_cnt >= 10u) {
    uint8_t blk = s_jb_rx_bytes[1];
    size_t off = (size_t)blk * 8u;
    if (off + 8u <= sizeof(s_sim_eeprom)) {
      memcpy(&s_sim_eeprom[off], &s_jb_rx_bytes[2], 8u);
      uint8_t ack = 0x00u;
      jb_queue_response(&ack, 1u);
    }
  }
  s_jb_rx_byte_cnt = 0u;
  s_jb_cur_bit = 0u;
  s_jb_cur_byte = 0u;
  s_jb_low_cycles = 0u;
  s_jb_recv_phase = 0u;
}

static void handle_flashram_write32(uint32_t addr, uint32_t val) {
  if (addr == 0x08010000u) {
    uint32_t op = val & 0xFF000000u;
    if (op == 0xE1000000u || op == 0xF0000000u || op == 0xB4000000u) {
      s_flashram_mode = op;
    } else if (op == 0x4B000000u) {
      s_flashram_erase_page = val & 0xFFFFu;
      s_flashram_pending_op = 0x4B000000u;
    } else if (op == 0x78000000u) {
      s_flashram_pending_op = 0x78000000u;
    } else if (op == 0xA5000000u) {
      s_flashram_write_page = val & 0xFFFFu;
      s_flashram_pending_op = 0xA5000000u;
    } else if (op == 0xD2000000u) {
      if (s_flashram_pending_op == 0x78000000u) {
        size_t off = (size_t)s_flashram_erase_page * 128u;
        if (off + 128u <= sizeof(s_sim_flashram)) {
          memset(&s_sim_flashram[off], 0xFF, 128u);
        }
      } else if (s_flashram_pending_op == 0xA5000000u) {
        size_t off = (size_t)s_flashram_write_page * 128u;
        if (off + 128u <= sizeof(s_sim_flashram)) {
          memcpy(&s_sim_flashram[off], s_sim_flashram_buf, 128u);
        }
      }
      s_flashram_pending_op = 0u;
    }
  } else if (addr >= 0x08000000u && addr < 0x08000080u && s_flashram_mode == 0xB4000000u) {
    size_t off = (size_t)(addr - 0x08000000u);
    s_sim_flashram_buf[off] = (uint8_t)(val >> 24);
    s_sim_flashram_buf[off + 1u] = (uint8_t)(val >> 16);
    s_sim_flashram_buf[off + 2u] = (uint8_t)(val >> 8);
    s_sim_flashram_buf[off + 3u] = (uint8_t)(val & 0xFFu);
  }
}

void gpio_init(unsigned int gpio) {
  if (gpio < 30u) {
    s_gpio_dir[gpio] = GPIO_IN;
    s_gpio_out[gpio] = 0u;
  }
}

void gpio_set_dir(unsigned int gpio, bool out) {
  if (gpio < 30u) {
    uint8_t prev_dir = s_gpio_dir[gpio];
    s_gpio_dir[gpio] = out ? GPIO_OUT : GPIO_IN;
    if (gpio == 24u && prev_dir == GPIO_OUT && !out && s_gpio_out[24u] == 0u && s_jb_low_cycles > 0u) {
      if (s_jb_cur_bit == 0u && s_jb_rx_byte_cnt > 0u && s_jb_low_cycles < 250u) {
        s_jb_low_cycles = 0u;
        jb_on_host_command_complete();
      } else {
        uint8_t bval = (s_jb_low_cycles >= 250u) ? 0u : 1u;
        s_jb_cur_byte = (uint8_t)((s_jb_cur_byte << 1) | bval);
        s_jb_low_cycles = 0u;
        if (++s_jb_cur_bit == 8u) {
          if (s_jb_rx_byte_cnt < sizeof(s_jb_rx_bytes)) {
            s_jb_rx_bytes[s_jb_rx_byte_cnt++] = s_jb_cur_byte;
          }
          s_jb_cur_byte = 0u;
          s_jb_cur_bit = 0u;
        }
      }
    }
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
        if (s_latched_addr >= 0x10000000u && (s_latched_addr - 0x10000000u + 1u) < sizeof(s_sim_rom)) {
          uint32_t off = s_latched_addr - 0x10000000u;
          s_sim_rom[off] = (uint8_t)(wval >> 8);
          s_sim_rom[off + 1u] = (uint8_t)(wval & 0xFFu);
        } else if (s_sim_save_mode == 3u && s_latched_addr >= 0x08000000u && s_latched_addr <= 0x08010002u) {
          if ((s_latched_addr & 2u) == 0u) {
            s_flashram_hi_word = wval;
          } else {
            uint32_t full32 = (((uint32_t)s_flashram_hi_word) << 16) | (uint32_t)wval;
            handle_flashram_write32(s_latched_addr - 2u, full32);
          }
        } else if (s_latched_addr >= 0x08000000u && (s_latched_addr - 0x08000000u + 1u) < sizeof(s_sim_sram)) {
          uint32_t off = s_latched_addr - 0x08000000u;
          s_sim_sram[off] = (uint8_t)(wval >> 8);
          s_sim_sram[off + 1u] = (uint8_t)(wval & 0xFFu);
        }
      }
    }
    s_gpio_out[gpio] = value ? 1u : 0u;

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
      if (prev == 0u && value && s_latched_addr >= 0x10000000u && s_latched_addr < 0xFFFFFFFEu) {
        s_latched_addr += 2u;
      }
    }
  }
}

void gpio_pull_up(unsigned int gpio) {
  if (gpio < 30u) s_gpio_pullup[gpio] = 1u;
}

void gpio_disable_pulls(unsigned int gpio) {
  if (gpio < 30u) s_gpio_pullup[gpio] = 0u;
}

void gpio_set_dir_masked(uint32_t mask, uint32_t dir_mask) { for (unsigned int p = 0u; p < 30u; ++p) { if (mask & (1u << p)) { s_gpio_dir[p] = (dir_mask & (1u << p)) ? GPIO_OUT : GPIO_IN; } } }
void gpio_put_masked(uint32_t mask, uint32_t value) {
  for (unsigned int p = 0u; p < 30u; ++p) {
    if (mask & (1u << p)) {
      s_gpio_out[p] = (value & (1u << p)) ? 1u : 0u;
    }
  }
}

bool gpio_get(unsigned int gpio) {
  if (gpio == 24u && s_gpio_dir[24u] == GPIO_IN) {
    if (s_jb_tx_idx >= s_jb_tx_count && s_jb_rx_byte_cnt > 0u) {
      jb_on_host_command_complete();
    }
    if (s_jb_tx_idx >= s_jb_tx_count) {
      return true;
    }
    /* Emulate 3-step Joybus bit waveform: start low -> bit level -> high release */
    if (s_jb_recv_phase == 0u) {
      s_jb_recv_phase = 1u;
      return true;
    } else if (s_jb_recv_phase == 1u) {
      s_jb_recv_phase = 2u;
      return false;
    } else if (s_jb_recv_phase == 2u) {
      s_jb_recv_phase = 3u;
      return (s_jb_tx_bits[s_jb_tx_idx] != 0u);
    } else {
      s_jb_recv_phase = 0u;
      s_jb_tx_idx++;
      return true;
    }
  }
  return (gpio < 30u) ? (s_gpio_out[gpio] != 0u) : false;
}

uint32_t gpio_get_all(void) {
  uint32_t pins = 0u;
  for (unsigned int p = 16u; p < 30u; ++p) {
    if (s_gpio_out[p]) pins |= (1u << p);
  }
  if (s_rd_low) {
    if (!s_cart_present) {
      pins |= (s_latched_addr & 0xFFFFu);
    } else if (s_cart_is_writable_flash && s_latched_addr >= 0x10000020u && s_latched_addr <= 0x10000060u) {
      uint16_t cfi_word = 0xFFFFu;
      switch (s_latched_addr) {
        case 0x10000020u: cfi_word = 'Q'; break;
        case 0x10000022u: cfi_word = 'R'; break;
        case 0x10000024u: cfi_word = 'Y'; break;
        case 0x1000004Eu: cfi_word = 25u; break;
        case 0x10000054u: cfi_word = 8u;  break;
        case 0x1000005Au: cfi_word = 0x00u; break;
        case 0x1000005Cu: cfi_word = 0x01u; break;
        case 0x1000005Eu: cfi_word = 0x00u; break;
        case 0x10000060u: cfi_word = 0x02u; break;
        default: break;
      }
      pins |= (uint32_t)cfi_word;
    } else if (s_latched_addr >= 0x10000000u && (s_latched_addr - 0x10000000u + 1u) < sizeof(s_sim_rom)) {
      uint32_t off = s_latched_addr - 0x10000000u;
      uint16_t word_be = (uint16_t)(((uint16_t)s_sim_rom[off] << 8) | (uint16_t)s_sim_rom[off + 1u]);
      pins |= (uint32_t)word_be;
    } else if (s_sim_save_mode == 4u && s_latched_addr >= 0x08000000u && s_latched_addr < 0x08010000u) {
      pins |= 0xFFFFu;
    } else if (s_sim_save_mode == 3u && s_latched_addr >= 0x08000000u && (s_latched_addr - 0x08000000u + 1u) < sizeof(s_sim_flashram)) {
      if (s_flashram_mode == 0xE1000000u) {
        uint32_t st = 0x11118001u;
        pins |= ((s_latched_addr & 2u) == 0u) ? (st >> 16) : (st & 0xFFFFu);
      } else {
        uint32_t off = s_latched_addr - 0x08000000u;
        uint16_t word_be = (uint16_t)(((uint16_t)s_sim_flashram[off] << 8) | (uint16_t)s_sim_flashram[off + 1u]);
        pins |= (uint32_t)word_be;
      }
    } else if (s_latched_addr >= 0x08000000u && (s_latched_addr - 0x08000000u + 1u) < sizeof(s_sim_sram)) {
      uint32_t off = s_latched_addr - 0x08000000u;
      uint16_t word_be = (uint16_t)(((uint16_t)s_sim_sram[off] << 8) | (uint16_t)s_sim_sram[off + 1u]);
      pins |= (uint32_t)word_be;
    }
  }
  return pins;
}

static uint32_t s_last_wait_us = 0u;
void busy_wait_us(uint64_t delay_us) {
  uint32_t d = (uint32_t)delay_us;
  if (s_gpio_dir[24u] == GPIO_OUT && s_gpio_out[24u] == 0u) {
    s_last_wait_us = d;
  } else if (s_gpio_dir[24u] == GPIO_IN && s_last_wait_us > 0u) {
    if (s_last_wait_us == 1u && d == 2u) {
      jb_on_host_command_complete();
    } else if (s_last_wait_us == 1u && d == 3u) {
      s_jb_cur_byte = (uint8_t)((s_jb_cur_byte << 1) | 1u);
      if (++s_jb_cur_bit == 8u) {
        if (s_jb_rx_byte_cnt < sizeof(s_jb_rx_bytes)) s_jb_rx_bytes[s_jb_rx_byte_cnt++] = s_jb_cur_byte;
        s_jb_cur_byte = 0u;
        s_jb_cur_bit = 0u;
      }
    } else if (s_last_wait_us == 3u && d == 1u) {
      s_jb_cur_byte = (uint8_t)(s_jb_cur_byte << 1);
      if (++s_jb_cur_bit == 8u) {
        if (s_jb_rx_byte_cnt < sizeof(s_jb_rx_bytes)) s_jb_rx_bytes[s_jb_rx_byte_cnt++] = s_jb_cur_byte;
        s_jb_cur_byte = 0u;
        s_jb_cur_bit = 0u;
      }
    }
    s_last_wait_us = 0u;
  }
}

void busy_wait_ms(uint32_t delay_ms) { (void)delay_ms; }
void busy_wait_us_32(uint32_t delay_us) { (void)delay_us; }
void busy_wait_at_least_cycles(uint64_t minimum_cycles) {
  if (s_gpio_dir[24u] == GPIO_OUT && s_gpio_out[24u] == 0u) {
    s_jb_low_cycles = minimum_cycles;
  } else if (s_gpio_dir[24u] == GPIO_IN && s_jb_low_cycles > 0u) {
    s_jb_low_cycles = 0u;
  }
}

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
  memset(s_sim_eeprom, 0xFF, sizeof(s_sim_eeprom));
  memset(s_sim_flashram, 0xFF, sizeof(s_sim_flashram));

  s_sim_rom[0] = 0x80u; s_sim_rom[1] = 0x37u; s_sim_rom[2] = 0x12u; s_sim_rom[3] = 0x40u;
  memcpy(s_sim_rom + 0x20, "SUPER MARIO 64      ", 20u);
  memcpy(s_sim_rom + 0x3B, "NSME", 4u);
  for (size_t i = 0x40u; i < 4096u; ++i) {
    s_sim_rom[i] = (uint8_t)((i * 13u + 0x5Au) & 0xFFu);
  }
  memcpy(s_sim_sram, "MARIO64_SAVE_SLOT_A", 19u);
  memcpy(s_sim_eeprom, "EEP16K_SAVE_DATA", 16u);
  memcpy(s_sim_flashram, "FLASHRAM_1M_DATA", 16u);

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
  printf("[fw-sim] 1/10 Empty slot boot & /WE (GPIO 18) pull-up lock verified.\n");

  /* 2. Seat Original Nintendo Mask ROM -> Verify Original + SRAM Save Read */
  s_cart_present = true;
  s_cart_is_writable_flash = false;
  s_sim_save_mode = 0u;
  rlen = exchange_frame(&st, 120u, CMD_VERIFY_ORIGINAL, 2u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  n64p_verify_rsp_t vrsp;
  memcpy(&vrsp, rsp + sizeof(n64p_pkt_hdr_t) + 1u, sizeof(vrsp));
  assert(vrsp.cart_state == CART_STATE_IDENTIFIED);
  assert(vrsp.is_original_maskrom == 1u);
  assert(vrsp.cfi_detected == 0u);
  assert((vrsp.save_type_hint & 0x0Fu) == N64P_SAVE_SRAM_32K);
  assert(vrsp.header_word0 == 0x80371240u);
  assert(vrsp.header_crc32 == crc32_ieee(s_sim_rom, 64u));

  n64p_read_range_req_t sreq = {N64P_REGION_SRAM, {0u, 0u, 0u}, 0u, 64u};
  rlen = exchange_frame(&st, 125u, CMD_READ_RANGE, 3u, &sreq, sizeof(sreq), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, "MARIO64_SAVE_SLOT_A", 19u) == 0);
  printf("[fw-sim] 2/10 Original Mask ROM (NSME) + on-cart SRAM save read verified.\n");

  /* 3. Swap to Writable CFI Flash Repro -> Verify CFI QRY detection */
  s_cart_is_writable_flash = true;
  rlen = exchange_frame(&st, 130u, CMD_PROBE_FLASH, 4u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  n64p_flash_probe_rsp_t frsp;
  memcpy(&frsp, rsp + sizeof(n64p_pkt_hdr_t) + 1u, sizeof(frsp));
  assert(frsp.cfi_present == 1u);
  assert(frsp.cfi_id_bytes[0] == 'Q' && frsp.cfi_id_bytes[1] == 'R' && frsp.cfi_id_bytes[2] == 'Y');
  assert(frsp.capacity_bytes == (32u * 1024u * 1024u));
  printf("[fw-sim] 3/10 Writable CFI Flash Repro (QRY, 32 MB) detection verified.\n");

  /* 4. Read 224B ROM range over latched AD0-AD15 */
  s_cart_is_writable_flash = false;
  n64p_read_range_req_t rreq = {N64P_REGION_ROM, {0u, 0u, 0u}, 0u, 224u};
  rlen = exchange_frame(&st, 140u, CMD_READ_RANGE, 5u, &rreq, sizeof(rreq), rsp, sizeof(rsp));
  assert(rlen == sizeof(n64p_pkt_hdr_t) + 1u + 224u);
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, s_sim_rom, 224u) == 0);
  printf("[fw-sim] 4/10 224B ROM Read-Range over latched AD0-AD15 verified.\n");

  /* 5. Reject erase/write while locked, arm with magic + cart CRC, then auto-disarm on timeout */
  n64p_erase_block_req_t dummy_ereq = {N64P_REGION_ROM, {0u, 0u, 0u}, 0x200u, 16u};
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
  printf("[fw-sim] 5/10 Write-lock rejection, CMD_ARM_WRITE, and auto-disarm timeout verified.\n");

  /* 6. USB disconnect immediately locks /WE */
  rlen = exchange_frame(&st, 5300u, CMD_ARM_WRITE, 8u, &areq, sizeof(areq), rsp, sizeof(rsp));
  assert(s_gpio_dir[N64P_WE_GPIO] == GPIO_OUT);
  proto_on_usb_disconnect(&st);
  assert(st.we_armed == WRITE_LOCK_LOCKED);
  assert(s_gpio_dir[N64P_WE_GPIO] == GPIO_IN);
  printf("[fw-sim] 6/10 USB disconnect immediate /WE fail-safe verified.\n");

  /* 7. CMD_REBOOT_BOOTSEL (0x7F) enters ROM bootloader for factory/CFW UF2 swap */
  rlen = exchange_frame(&st, 5400u, CMD_REBOOT_BOOTSEL, 9u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(s_bootsel_triggered == true);
  assert(s_bootsel_usb_mask == 0u && s_bootsel_iface_mask == 0u);
  printf("[fw-sim] 7/10 CMD_REBOOT_BOOTSEL (0x7F) ROM bootloader entry verified.\n");

  /* 8. Armed ROM write + read-back verification */
  st.cart_state = CART_STATE_IDENTIFIED;
  st.header_crc32 = vrsp.header_crc32;
  n64p_arm_write_req_t armed_req = {N64P_ARM_MAGIC, vrsp.header_crc32, 8000u};
  rlen = exchange_frame(&st, 5600u, CMD_ARM_WRITE, 10u, &armed_req, sizeof(armed_req), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);

  n64p_erase_block_req_t ereq = {N64P_REGION_ROM, {0u, 0u, 0u}, 0x200u, 8u};
  rlen = exchange_frame(&st, 5610u, CMD_ERASE_BLOCK, 11u, &ereq, sizeof(ereq), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);

  uint8_t wbuf[sizeof(n64p_write_buf_hdr_t) + 6u];
  n64p_write_buf_hdr_t whdr = {N64P_REGION_ROM, {0u, 0u, 0u}, 0x200u, 6u};
  uint8_t wdata[6u] = {0xA1u, 0xB2u, 0xC3u, 0xD4u, 0xE5u, 0xF6u};
  memcpy(wbuf, &whdr, sizeof(whdr));
  memcpy(wbuf + sizeof(whdr), wdata, sizeof(wdata));
  rlen = exchange_frame(&st, 5620u, CMD_WRITE_BUF, 12u, wbuf, sizeof(wbuf), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);

  n64p_read_range_req_t chk_req = {N64P_REGION_ROM, {0u, 0u, 0u}, 0x200u, 6u};
  rlen = exchange_frame(&st, 5630u, CMD_READ_RANGE, 13u, &chk_req, sizeof(chk_req), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, wdata, sizeof(wdata)) == 0);
  printf("[fw-sim] 8/10 Armed CMD_ERASE_BLOCK, CMD_WRITE_BUF, and read-back verified.\n");

  /* 9. Joybus Serial EEPROM 16K (GPIO 24/25) auto-detect, read, write & verify */
  s_sim_save_mode = 2u;
  rlen = exchange_frame(&st, 5640u, CMD_VERIFY_ORIGINAL, 14u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  memcpy(&vrsp, rsp + sizeof(n64p_pkt_hdr_t) + 1u, sizeof(vrsp));
  assert((vrsp.save_type_hint & 0x0Fu) == N64P_SAVE_EEPROM_16K);

  n64p_read_range_req_t eep_rreq = {N64P_REGION_EEPROM, {0u, 0u, 0u}, 0u, 16u};
  rlen = exchange_frame(&st, 5650u, CMD_READ_RANGE, 15u, &eep_rreq, sizeof(eep_rreq), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, "EEP16K_SAVE_DATA", 16u) == 0);

  uint8_t eep_wbuf[sizeof(n64p_write_buf_hdr_t) + 8u];
  n64p_write_buf_hdr_t eep_whdr = {N64P_REGION_EEPROM, {0u, 0u, 0u}, 8u, 8u};
  uint8_t eep_patch[8u] = {'B', 'A', 'N', 'J', 'O', '1', '6', 'K'};
  memcpy(eep_wbuf, &eep_whdr, sizeof(eep_whdr));
  memcpy(eep_wbuf + sizeof(eep_whdr), eep_patch, sizeof(eep_patch));
  rlen = exchange_frame(&st, 5660u, CMD_WRITE_BUF, 16u, eep_wbuf, sizeof(eep_wbuf), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);

  n64p_read_range_req_t eep_chk = {N64P_REGION_EEPROM, {0u, 0u, 0u}, 8u, 8u};
  rlen = exchange_frame(&st, 5670u, CMD_READ_RANGE, 17u, &eep_chk, sizeof(eep_chk), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, eep_patch, 8u) == 0);
  printf("[fw-sim] 9/10 Joybus EEPROM 4K/16K (GPIO 24/25) auto-detect, read & write verified.\n");

  /* 10. 1-Mbit FlashRAM (0x08010000 command state machine) auto-detect, read, page write & verify */
  s_sim_save_mode = 3u;
  rlen = exchange_frame(&st, 5680u, CMD_VERIFY_ORIGINAL, 18u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  memcpy(&vrsp, rsp + sizeof(n64p_pkt_hdr_t) + 1u, sizeof(vrsp));
  assert((vrsp.save_type_hint & 0x0Fu) == N64P_SAVE_FLASHRAM_1M);

  n64p_read_range_req_t fl_rreq = {N64P_REGION_FLASHRAM, {0u, 0u, 0u}, 0u, 16u};
  rlen = exchange_frame(&st, 5690u, CMD_READ_RANGE, 19u, &fl_rreq, sizeof(fl_rreq), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, "FLASHRAM_1M_DATA", 16u) == 0);

  uint8_t fl_wbuf[sizeof(n64p_write_buf_hdr_t) + 128u];
  n64p_write_buf_hdr_t fl_whdr = {N64P_REGION_FLASHRAM, {0u, 0u, 0u}, 128u, 128u};
  uint8_t fl_page[128u];
  memset(fl_page, 0x5Au, sizeof(fl_page));
  memcpy(fl_page, "MAJORAS_MASK_1M", 15u);
  memcpy(fl_wbuf, &fl_whdr, sizeof(fl_whdr));
  memcpy(fl_wbuf + sizeof(fl_whdr), fl_page, sizeof(fl_page));
  rlen = exchange_frame(&st, 5700u, CMD_WRITE_BUF, 20u, fl_wbuf, sizeof(fl_wbuf), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);

  n64p_read_range_req_t fl_chk = {N64P_REGION_FLASHRAM, {0u, 0u, 0u}, 128u, 128u};
  rlen = exchange_frame(&st, 5710u, CMD_READ_RANGE, 21u, &fl_chk, sizeof(fl_chk), rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  assert(memcmp(rsp + sizeof(n64p_pkt_hdr_t) + 1u, fl_page, 128u) == 0);
  printf("[fw-sim] 10/10 1-Mbit FlashRAM (0x08010000) auto-detect, read & 128B page write verified.\n");

  /* 11. Floating-bus / open-bus 0x08000000 -> N64P_SAVE_NONE (no false SRAM detection) */
  s_sim_save_mode = 4u;
  rlen = exchange_frame(&st, 5720u, CMD_VERIFY_ORIGINAL, 22u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_OK);
  memcpy(&vrsp, rsp + sizeof(n64p_pkt_hdr_t) + 1u, sizeof(vrsp));
  assert((vrsp.save_type_hint & 0x0Fu) == N64P_SAVE_NONE);
  printf("[fw-sim] 11/12 Floating-bus 0x08000000 rejected as N64P_SAVE_NONE verified.\n");

  /* 12. Cart removal clears stale CFI cache metadata */
  s_cart_present = false;
  s_cart_is_writable_flash = false;
  uint8_t probed_state = CART_STATE_IDENTIFIED;
  bus_n64_probe_cart_state(&probed_state, NULL, NULL);
  assert(probed_state == CART_STATE_NONE);
  rlen = exchange_frame(&st, 5730u, CMD_PROBE_FLASH, 23u, NULL, 0u, rsp, sizeof(rsp));
  assert(rsp[sizeof(n64p_pkt_hdr_t)] == STATUS_ERR_NO_CART);
  memcpy(&frsp, rsp + sizeof(n64p_pkt_hdr_t) + 1u, sizeof(frsp));
  assert(frsp.cfi_present == 0u);
  assert(frsp.capacity_bytes == 0u);
  assert(frsp.erase_block_bytes == 0u);
  assert(frsp.write_buf_bytes == 0u);
  printf("[fw-sim] 12/12 Stale CFI cache cleared on cart removal verified.\n");
  return 0;
}
