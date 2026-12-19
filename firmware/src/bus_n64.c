#include "pico/time.h"
#include "bus_n64.h"

#include <string.h>
#include "hardware/gpio.h"
#include "hardware/clocks.h"
#include "hardware/pwm.h"
#include "hardware/sync.h"

enum {
  N64_RD_GPIO          = 19u,
  N64_CIC_DCLK_GPIO    = 20u,
  N64_CIC_DIO_GPIO     = 21u,
  N64_COLD_RST_GPIO    = 22u,
  N64_EEPROM_DAT_PIN   = 24u,
  N64_EEPROM_CLK_PIN   = 25u,
  N64_ALEL_INIT_GPIO   = 17u,
  N64_ALEH_INIT_GPIO   = 28u,
  N64_ALEL_PI_GPIO     = 16u,
  N64_ALEH_PI_GPIO     = 17u,
  N64_HDR_MAGIC_BE     = 0x80371240u,
  N64_DEFAULT_BLK_SZ   = 4096u,
  N64_FLASHRAM_BASE    = 0x08000000u,
  N64_FLASHRAM_CMD     = 0x08010000u,
};

typedef struct bus_cache_s {
  bool     has_cached_probe;
  uint8_t  remap_pi;
  uint8_t  last_cart_state;
  uint8_t  save_type_hint;
  uint32_t last_header_word0;
  uint32_t last_header_crc32;
  uint8_t  cfi_present;
  uint8_t  cfi_id_bytes[3];
  uint32_t capacity_bytes;
  uint32_t erase_block_bytes;
  uint32_t write_buf_bytes;
  uint8_t  protected_sectors;
} bus_cache_t;

static bus_cache_t s_bus_cache = {0};

static uint32_t bus_crc32(const uint8_t *data, size_t len) {
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0u; i < len; i++) {
    crc ^= (uint32_t)data[i];
    for (uint8_t b = 0u; b < 8u; b++) {
      if (crc & 1u) {
        crc = (crc >> 1) ^ 0xEDB88320u;
      } else {
        crc >>= 1;
      }
    }
  }
  return crc ^ 0xFFFFFFFFu;
}

static bool s_ad_pins_initialized = false;

static void ensure_ad_pins_init(void) {
  if (!s_ad_pins_initialized) {
    for (uint32_t pin = 0u; pin < 16u; pin++) {
      gpio_init(pin);
      gpio_disable_pulls(pin);
    }
    s_ad_pins_initialized = true;
  }
}

static void set_ad_bus_input(void) {
  ensure_ad_pins_init();
  gpio_set_dir_masked(0x0000FFFFu, 0x00000000u);
}

static void set_ad_bus_output(uint16_t word) {
  ensure_ad_pins_init();
  gpio_set_dir_masked(0x0000FFFFu, 0x0000FFFFu);
  gpio_put_masked(0x0000FFFFu, ((uint32_t)word) & 0xFFFFu);
}

static void release_bus_to_safe_idle(void) {
  /* Keep /WE (GPIO 18) locked as input with pull-up by default */
  gpio_init(N64P_WE_GPIO);
  gpio_set_dir(N64P_WE_GPIO, GPIO_IN);
  gpio_pull_up(N64P_WE_GPIO);

  /* Deassert /RD HIGH; never assert /RD and /WE simultaneously */
  gpio_init(N64_RD_GPIO);
  gpio_set_dir(N64_RD_GPIO, GPIO_OUT);
  gpio_put(N64_RD_GPIO, true);

  /* Keep ALE pins deasserted and AD0-AD15 tri-stated at idle */
  gpio_init(N64_ALEL_INIT_GPIO);
  gpio_set_dir(N64_ALEL_INIT_GPIO, GPIO_OUT);
  gpio_put(N64_ALEL_INIT_GPIO, false);

  gpio_init(N64_ALEH_INIT_GPIO);
  gpio_set_dir(N64_ALEH_INIT_GPIO, GPIO_OUT);
  gpio_put(N64_ALEH_INIT_GPIO, false);

  set_ad_bus_input();
}

static void latch_address_32(uint32_t addr, bool remap_pi) {
  uint32_t alel_pin = remap_pi ? N64_ALEL_PI_GPIO : N64_ALEL_INIT_GPIO;
  uint32_t aleh_pin = remap_pi ? N64_ALEH_PI_GPIO : N64_ALEH_INIT_GPIO;

  gpio_init(alel_pin);
  gpio_set_dir(alel_pin, GPIO_OUT);
  gpio_init(aleh_pin);
  gpio_set_dir(aleh_pin, GPIO_OUT);

  /* Match Auroxin v2.1 cascaded 74LVC16373 latch sequence:
   * Assert both ALEH and ALEL HIGH, present upper 16 bits, drop ALEH LOW,
   * present lower 16 bits, then drop ALEL LOW. */
  gpio_put(aleh_pin, true);
  gpio_put(alel_pin, true);
  set_ad_bus_output((uint16_t)(addr >> 16));
  busy_wait_us_32(1u);
  gpio_put(aleh_pin, false);
  busy_wait_us_32(1u);

  set_ad_bus_output((uint16_t)(addr & 0xFFFFu));
  busy_wait_us_32(1u);
  gpio_put(alel_pin, false);
  busy_wait_us_32(1u);
}

static uint16_t read_word16_at(uint32_t addr, bool remap_pi) {
  latch_address_32(addr, remap_pi);
  set_ad_bus_input();
  busy_wait_us_32(1u);

  gpio_put(N64_RD_GPIO, false);
  busy_wait_us_32(2u);
  uint16_t val = (uint16_t)(gpio_get_all() & 0xFFFFu);
  gpio_put(N64_RD_GPIO, true);
  busy_wait_us_32(1u);
  return val;
}

static void write_word16_at(uint32_t addr, uint16_t val, bool remap_pi) {
  /* Never assert /RD while driving /WE */
  gpio_put(N64_RD_GPIO, true);
  latch_address_32(addr, remap_pi);
  set_ad_bus_output(val);

  gpio_put(N64P_WE_GPIO, false);
  busy_wait_us_32(1u);
  gpio_put(N64P_WE_GPIO, true);
  set_ad_bus_input();
}

static uint32_t read_word32_at(uint32_t addr, bool remap_pi) {
  uint16_t hi = read_word16_at(addr, remap_pi);
  uint16_t lo = read_word16_at(addr + 2u, remap_pi);
  return (((uint32_t)hi) << 16) | (uint32_t)lo;
}

static void write_word32_at(uint32_t addr, uint32_t val, bool remap_pi) {
  write_word16_at(addr, (uint16_t)(val >> 16), remap_pi);
  write_word16_at(addr + 2u, (uint16_t)(val & 0xFFFFu), remap_pi);
}

static void issue_read_array_reset(bool remap_pi) {
  (void)read_word16_at(0x10000000u, remap_pi);
  release_bus_to_safe_idle();
}

/* =========================================================================
 * Joybus 1-Wire Serial EEPROM Protocol (GPIO 24 Data, GPIO 25 Clock)
 * ========================================================================= */
static bool s_joybus_clk_started __attribute__((unused)) = false;

#if !defined(PICO_SIM_MOCK)
#include "hardware/pio.h"
#include "joybus.pio.h"

static bool s_jb_pio_ready = false;
static unsigned int s_jb_pio_offset = 0u;

static void joybus_pio_init_once(void) {
  if (s_jb_pio_ready) {
    return;
  }
  pio_gpio_init(pio0, N64_EEPROM_DAT_PIN);
  gpio_pull_up(N64_EEPROM_DAT_PIN);
  s_jb_pio_offset = pio_add_program(pio0, &joybus_program);
  s_jb_pio_ready = true;
}

static void joybus_pio_set_mode(bool tx_mode) {
  joybus_pio_init_once();
  pio_sm_set_enabled(pio0, 0u, false);
  pio_sm_clear_fifos(pio0, 0u);
  pio_sm_restart(pio0, 0u);
  pio_sm_config c = joybus_program_get_default_config(s_jb_pio_offset);
  sm_config_set_set_pins(&c, N64_EEPROM_DAT_PIN, 1u);
  sm_config_set_in_pins(&c, N64_EEPROM_DAT_PIN);
  sm_config_set_sideset_pins(&c, N64_EEPROM_DAT_PIN);
  sm_config_set_out_shift(&c, false, true, 8u);
  sm_config_set_in_shift(&c, false, true, 8u);
  sm_config_set_clkdiv(&c, 5.0f);
  unsigned int entry = s_jb_pio_offset + (tx_mode ? joybus_offset_outmode : joybus_offset_inmode);
  pio_sm_init(pio0, 0u, entry, &c);
  pio_sm_set_enabled(pio0, 0u, true);
}

static void joybus_ensure_clk_2mhz(void);
static void joybus_send_byte(uint8_t byte);
static void joybus_send_stop(void);

static void joybus_convert_to_pio(const uint8_t *cmd, size_t len,
                                  uint32_t *out_words, size_t *out_len) {
  if (len == 0u) {
    *out_len = 0u;
    return;
  }
  size_t words = (len / 2u) + 1u;
  for (size_t i = 0u; i < words; ++i) {
    out_words[i] = 0u;
  }
  for (size_t i = 0u; i < len; ++i) {
    for (int j = 0; j < 8; ++j) {
      size_t bit_pos = 2u * (8u * (i % 2u) + (size_t)j);
      out_words[i / 2u] |= (uint32_t)(1u << (bit_pos + 1u));
      if ((cmd[i] & (0x80u >> j)) != 0u) {
        out_words[i / 2u] |= (uint32_t)(1u << bit_pos);
      }
    }
  }
  /* End/stop bit + Y=0 terminator to force hardware jmp !Y inmode */
  out_words[len / 2u] |= (uint32_t)(3u << (2u * (8u * (len % 2u))));
  *out_len = words;
}

static void joybus_ensure_clk_2mhz(void) {
  if (s_joybus_clk_started) {
    return;
  }
  uint offset = pio_add_program(pio1, &joybus_program);
  pio_gpio_init(pio1, N64_EEPROM_CLK_PIN);
  pio_sm_set_consecutive_pindirs(pio1, 1u, N64_EEPROM_CLK_PIN, 1u, true);
  pio_sm_config c = joybus_program_get_default_config(offset);
  sm_config_set_set_pins(&c, N64_EEPROM_CLK_PIN, 1u);
  sm_config_set_clkdiv(&c, 5.0f);
  pio_sm_init(pio1, 1u, offset + joybus_offset_clockgen, &c);
  pio_sm_set_enabled(pio1, 1u, true);
  busy_wait_us_32(500u);
  s_joybus_clk_started = true;
}

static void joybus_encode_pio(const uint8_t *cmd, size_t len, uint32_t *out, size_t *out_len) {
  size_t words = (len / 2u) + 1u;
  for (size_t i = 0u; i < words; ++i) {
    out[i] = 0u;
  }
  for (size_t i = 0u; i < len; ++i) {
    for (int j = 0; j < 8; ++j) {
      uint32_t bit_pos = 2u * (uint32_t)(8u * (i % 2u) + (size_t)j);
      out[i / 2u] |= (1u << (bit_pos + 1u));
      if ((cmd[i] & (0x80u >> j)) != 0u) {
        out[i / 2u] |= (1u << bit_pos);
      }
    }
  }
  /* Stop bit (value=1, valid=1); remaining upper bits are 0 -> Y=0 jumps to inmode */
  out[len / 2u] |= (3u << (2u * (uint32_t)(8u * (len % 2u))));
  *out_len = words;
}

static void joybus_init_idle(void) {
  if (!s_joybus_clk_started) {
    gpio_init(N64_EEPROM_CLK_PIN);
    gpio_set_dir(N64_EEPROM_CLK_PIN, GPIO_OUT);
    gpio_put(N64_EEPROM_CLK_PIN, true);
  }
  gpio_init(N64_EEPROM_DAT_PIN);
  gpio_set_dir(N64_EEPROM_DAT_PIN, GPIO_IN);
  gpio_pull_up(N64_EEPROM_DAT_PIN);
}

static bool joybus_pio_tx_and_rx(const uint8_t *tx, size_t tx_len, uint8_t *rx, size_t rx_len) {
  if (tx_len > 22u) { return false; }

  joybus_ensure_clk_2mhz();
  joybus_pio_init_once();

  uint32_t encoded[12];
  size_t encoded_len = 0u;
  joybus_encode_pio(tx, tx_len, encoded, &encoded_len);

  pio_gpio_init(pio0, N64_EEPROM_DAT_PIN);
  gpio_pull_up(N64_EEPROM_DAT_PIN);

  pio_sm_config c = joybus_program_get_default_config(s_jb_pio_offset);
  sm_config_set_in_pins(&c, N64_EEPROM_DAT_PIN);
  sm_config_set_out_pins(&c, N64_EEPROM_DAT_PIN, 1u);
  sm_config_set_set_pins(&c, N64_EEPROM_DAT_PIN, 1u);
  sm_config_set_clkdiv(&c, 5.0f);
  sm_config_set_out_shift(&c, true, false, 32u);
  sm_config_set_in_shift(&c, false, true, 8u);

  pio_sm_set_enabled(pio0, 0u, false);
  pio_sm_clear_fifos(pio0, 0u);
  pio_sm_init(pio0, 0u, s_jb_pio_offset + joybus_offset_outmode, &c);
  pio_sm_set_enabled(pio0, 0u, true);

  for (size_t i = 0u; i < encoded_len; ++i) {
    pio_sm_put_blocking(pio0, 0u, encoded[i]);
  }

  bool ok = true;
  for (size_t i = 0u; i < rx_len; ++i) {
    uint32_t timeout = 2500u;
    while (pio_sm_is_rx_fifo_empty(pio0, 0u) && timeout > 0u) {
      busy_wait_us_32(1u);
      timeout--;
    }
    if (timeout == 0u) {
      ok = false;
      break;
    }
    rx[i] = (uint8_t)(pio_sm_get(pio0, 0u) & 0xFFu);
  }

  pio_sm_set_enabled(pio0, 0u, false);
  gpio_init(N64_EEPROM_DAT_PIN);
  gpio_set_dir(N64_EEPROM_DAT_PIN, GPIO_IN);
  gpio_pull_up(N64_EEPROM_DAT_PIN);
  return ok;
}

#else
static void joybus_init_idle(void) {
  gpio_init(N64_EEPROM_CLK_PIN);
  gpio_set_dir(N64_EEPROM_CLK_PIN, GPIO_OUT);
  gpio_put(N64_EEPROM_CLK_PIN, true);
  gpio_init(N64_EEPROM_DAT_PIN);
  gpio_set_dir(N64_EEPROM_DAT_PIN, GPIO_IN);
  gpio_pull_up(N64_EEPROM_DAT_PIN);
}

static void joybus_send_bit(bool bit) {
  const uint32_t cpu_us = 125u;
  gpio_set_dir(N64_EEPROM_DAT_PIN, GPIO_OUT);
  gpio_put(N64_EEPROM_DAT_PIN, false);
  if (bit) {
    busy_wait_at_least_cycles(cpu_us * 1u);
    gpio_set_dir(N64_EEPROM_DAT_PIN, GPIO_IN);
    busy_wait_at_least_cycles(cpu_us * 3u);
  } else {
    busy_wait_at_least_cycles(cpu_us * 3u);
    gpio_set_dir(N64_EEPROM_DAT_PIN, GPIO_IN);
    busy_wait_at_least_cycles(cpu_us * 1u);
  }
}

static void joybus_send_byte(uint8_t byte) {
  for (int i = 7; i >= 0; i--) {
    joybus_send_bit(((byte >> i) & 1u) != 0u);
  }
}

static void joybus_send_stop(void) {
  const uint32_t cpu_us = 125u;
  gpio_set_dir(N64_EEPROM_DAT_PIN, GPIO_OUT);
  gpio_put(N64_EEPROM_DAT_PIN, false);
  busy_wait_at_least_cycles(cpu_us * 1u);
  gpio_set_dir(N64_EEPROM_DAT_PIN, GPIO_IN);
}

static bool joybus_recv_bit(bool *out_bit) {
  uint32_t timeout = 200u;
  while (gpio_get(N64_EEPROM_DAT_PIN) && timeout > 0u) {
    busy_wait_us_32(1u);
    timeout--;
  }
  if (timeout == 0u) {
    return false;
  }
  busy_wait_us_32(2u);
  *out_bit = gpio_get(N64_EEPROM_DAT_PIN);
  timeout = 200u;
  while (!gpio_get(N64_EEPROM_DAT_PIN) && timeout > 0u) {
    busy_wait_us_32(1u);
    timeout--;
  }
  return (timeout > 0u);
}

static bool joybus_recv_bytes(uint8_t *dst, size_t len) {
  gpio_set_dir(N64_EEPROM_DAT_PIN, GPIO_IN);
  gpio_pull_up(N64_EEPROM_DAT_PIN);
  for (size_t idx = 0u; idx < len; idx++) {
    uint8_t val = 0u;
    for (int b = 7; b >= 0; b--) {
      bool bit = false;
      if (!joybus_recv_bit(&bit)) {
        return false;
      }
      if (bit) {
        val |= (uint8_t)(1u << b);
      }
    }
    dst[idx] = val;
  }
  bool stop_bit = false;
  (void)joybus_recv_bit(&stop_bit);
  return true;
}

static bool joybus_pio_tx_and_rx(const uint8_t *tx, size_t tx_len, uint8_t *rx, size_t rx_len) {
  joybus_init_idle();
  for (size_t i = 0u; i < tx_len; ++i) {
    joybus_send_byte(tx[i]);
  }
  joybus_send_stop();
  return joybus_recv_bytes(rx, rx_len);
}
#endif

static uint8_t eeprom_probe_type(void) {
  const uint8_t cmd[1] = {0x00u};
  for (int attempt = 0; attempt < 3; ++attempt) {
    uint8_t id[3] = {0u, 0u, 0u};
    if (joybus_pio_tx_and_rx(cmd, sizeof(cmd), id, sizeof(id))) {
      if (id[0] == 0x00u && id[1] == 0x80u) {
        return N64P_SAVE_EEPROM_4K;
      }
      if (id[0] == 0x00u && id[1] == 0xC0u) {
        return N64P_SAVE_EEPROM_16K;
      }
    }
    busy_wait_us_32(250u);
  }
  return N64P_SAVE_NONE;
}

static bool eeprom_read_block8(uint8_t block_idx, uint8_t out_block[8]) {
  const uint8_t cmd[2] = {0x04u, block_idx};
  for (int attempt = 0; attempt < 4; ++attempt) {
    if (joybus_pio_tx_and_rx(cmd, sizeof(cmd), out_block, 8u)) {
      busy_wait_us_32(200u);
      return true;
    }
    busy_wait_us_32(250u);
  }
  return false;
}

static bool eeprom_write_block8(uint8_t block_idx, const uint8_t in_block[8]) {
  uint8_t cmd[10];
  cmd[0] = 0x05u;
  cmd[1] = block_idx;
  memcpy(&cmd[2], in_block, 8u);
  uint8_t ack = 0xFFu;
  if (!joybus_pio_tx_and_rx(cmd, sizeof(cmd), &ack, 1u)) {
    return false;
  }
  busy_wait_ms(12u);
  return (ack == 0x00u);
}

/* =========================================================================
 * N64 1-Mbit FlashRAM Protocol (0x08000000 Data / 0x08010000 Command)
 * ========================================================================= */
static bool flashram_probe_present(bool remap_pi) {
  gpio_init(N64P_WE_GPIO);
  gpio_set_dir(N64P_WE_GPIO, GPIO_OUT);
  gpio_put(N64P_WE_GPIO, true);

  write_word32_at(N64_FLASHRAM_CMD, 0xE1000000u, remap_pi);
  busy_wait_us_32(10u);
  uint32_t st = read_word32_at(N64_FLASHRAM_BASE, remap_pi);
  write_word32_at(N64_FLASHRAM_CMD, 0xF0000000u, remap_pi);
  release_bus_to_safe_idle();

  return (st == 0x11118001u || (st >> 16) == 0x00C2u || (st >> 16) == 0x0032u);
}

static void flashram_read_bytes(uint32_t offset, uint8_t *dst, uint16_t len, bool remap_pi) {
  /* FlashRAM reads return 16-bit halfwords at half-address offsets */
  uint16_t i = 0u;
  while ((uint16_t)(i + 1u) < len) {
    uint32_t phys = N64_FLASHRAM_BASE + ((offset + i) >> 1) * 2u;
    uint16_t w = read_word16_at(phys, remap_pi);
    dst[i] = (uint8_t)(w >> 8);
    dst[i + 1u] = (uint8_t)(w & 0xFFu);
    i = (uint16_t)(i + 2u);
  }
  if (i < len) {
    uint32_t phys = N64_FLASHRAM_BASE + ((offset + i) >> 1) * 2u;
    uint16_t w = read_word16_at(phys, remap_pi);
    dst[i] = (uint8_t)(w >> 8);
  }
}

static void flashram_erase_sector(uint32_t sector_offset, bool remap_pi) {
  uint32_t page = (sector_offset / 128u) & 0xFFFFu;
  write_word32_at(N64_FLASHRAM_CMD, 0x4B000000u | page, remap_pi);
  write_word32_at(N64_FLASHRAM_CMD, 0x78000000u, remap_pi);
  write_word32_at(N64_FLASHRAM_CMD, 0xD2000000u, remap_pi);
  busy_wait_ms(15u);
  write_word32_at(N64_FLASHRAM_CMD, 0xF0000000u, remap_pi);
}

static void flashram_write_page128(uint32_t offset, const uint8_t *src, uint16_t len, bool remap_pi) {
  uint8_t page_buf[128u];
  memset(page_buf, 0xFF, sizeof(page_buf));
  uint16_t copy_len = (len > 128u) ? 128u : len;
  memcpy(page_buf, src, copy_len);

  write_word32_at(N64_FLASHRAM_CMD, 0xB4000000u, remap_pi);
  for (uint16_t i = 0u; i < 128u; i += 2u) {
    uint16_t w = (uint16_t)(((uint16_t)page_buf[i] << 8) | (uint16_t)page_buf[i + 1u]);
    write_word16_at(N64_FLASHRAM_BASE + i, w, remap_pi);
  }
  uint32_t page = (offset / 128u) & 0xFFFFu;
  write_word32_at(N64_FLASHRAM_CMD, 0xA5000000u | page, remap_pi);
  write_word32_at(N64_FLASHRAM_CMD, 0xD2000000u, remap_pi);
  busy_wait_ms(5u);
  write_word32_at(N64_FLASHRAM_CMD, 0xF0000000u, remap_pi);
}

void bus_n64_init_safe(void) {
  release_bus_to_safe_idle();
  joybus_init_idle();

  gpio_init(N64_CIC_DCLK_GPIO);
  gpio_set_dir(N64_CIC_DCLK_GPIO, GPIO_IN);
  gpio_pull_up(N64_CIC_DCLK_GPIO);

  gpio_init(N64_CIC_DIO_GPIO);
  gpio_set_dir(N64_CIC_DIO_GPIO, GPIO_IN);
  gpio_pull_up(N64_CIC_DIO_GPIO);

  gpio_init(N64_COLD_RST_GPIO);
  gpio_set_dir(N64_COLD_RST_GPIO, GPIO_OUT);
  gpio_put(N64_COLD_RST_GPIO, true);
  busy_wait_ms(50u);
}

void bus_n64_probe_cart_state(uint8_t *out_cart_state,
                              uint32_t *out_header_word0,
                              uint32_t *out_header_crc32) {
  bus_n64_init_safe();

  bool remap = false;
  uint32_t w0 = 0u;
  for (int attempt = 0; attempt < 2; ++attempt) {
    w0 = read_word32_at(0x10000000u, false);
    if (w0 == N64_HDR_MAGIC_BE) {
      remap = false;
      break;
    }
    uint32_t w0_remap = read_word32_at(0x10000000u, true);
    if (w0_remap == N64_HDR_MAGIC_BE) {
      w0 = w0_remap;
      remap = true;
      break;
    }
    issue_read_array_reset(false);
  }
  issue_read_array_reset(remap);

  if (w0 == N64_HDR_MAGIC_BE) {
    uint8_t hdr_buf[64u];
    for (size_t i = 0u; i < sizeof(hdr_buf); i += 4u) {
      uint32_t word = read_word32_at(0x10000000u + (uint32_t)i, remap);
      hdr_buf[i + 0u] = (uint8_t)((word >> 24) & 0xFFu);
      hdr_buf[i + 1u] = (uint8_t)((word >> 16) & 0xFFu);
      hdr_buf[i + 2u] = (uint8_t)((word >> 8) & 0xFFu);
      hdr_buf[i + 3u] = (uint8_t)(word & 0xFFu);
    }
    issue_read_array_reset(remap);

    uint32_t crc = bus_crc32(hdr_buf, sizeof(hdr_buf));
    s_bus_cache.has_cached_probe = true;
    s_bus_cache.remap_pi = remap ? 1u : 0u;
    s_bus_cache.last_cart_state = CART_STATE_IDENTIFIED;
    s_bus_cache.last_header_word0 = w0;
    s_bus_cache.last_header_crc32 = crc;
  } else {
    s_bus_cache.remap_pi = 0u;
    s_bus_cache.last_cart_state = CART_STATE_NONE;
    s_bus_cache.save_type_hint = N64P_SAVE_NONE;
    s_bus_cache.last_header_word0 = 0u;
    s_bus_cache.last_header_crc32 = 0u;
    s_bus_cache.cfi_present = 0u;
    memset(s_bus_cache.cfi_id_bytes, 0, sizeof(s_bus_cache.cfi_id_bytes));
    s_bus_cache.capacity_bytes = 0u;
    s_bus_cache.erase_block_bytes = 0u;
    s_bus_cache.write_buf_bytes = 0u;
  }

  if (out_cart_state != NULL) {
    *out_cart_state = s_bus_cache.last_cart_state;
  }
  if (out_header_word0 != NULL) {
    *out_header_word0 = s_bus_cache.last_header_word0;
  }
  if (out_header_crc32 != NULL) {
    *out_header_crc32 = s_bus_cache.last_header_crc32;
  }
}

uint8_t bus_n64_verify_original(n64p_verify_rsp_t *out_rsp) {
  bus_n64_init_safe();
  if (out_rsp == NULL) {
    return STATUS_ERR_BAD_REQ;
  }
  memset(out_rsp, 0, sizeof(*out_rsp));

  uint8_t state = CART_STATE_NONE;
  uint32_t w0 = 0u;
  uint32_t crc = 0u;
  bus_n64_probe_cart_state(&state, &w0, &crc);

  bool remap = (s_bus_cache.remap_pi != 0u);
  out_rsp->cart_state = state;
  out_rsp->header_word0 = w0;
  out_rsp->header_crc32 = crc;
  if (state != CART_STATE_IDENTIFIED) {
    return STATUS_ERR_NO_CART;
  }

  uint16_t after_reset = read_word16_at(0x10000000u, remap);
  issue_read_array_reset(remap);
  out_rsp->is_original_maskrom = (after_reset == (uint16_t)(w0 >> 16)) ? 1u : 0u;
  out_rsp->cfi_detected = s_bus_cache.cfi_present;

  /* Auto-detect on-cartridge save hardware (EEPROM -> FlashRAM -> SRAM) */
  uint8_t eep = eeprom_probe_type();
  if (eep != N64P_SAVE_NONE) {
    s_bus_cache.save_type_hint = eep;
  } else if (flashram_probe_present(remap)) {
    s_bus_cache.save_type_hint = N64P_SAVE_FLASHRAM_1M;
  } else {
    uint16_t sram_w0 = read_word16_at(0x08000000u, remap);
    uint16_t sram_w1 = read_word16_at(0x08000002u, remap);
    uint16_t sram_w2 = read_word16_at(0x08000000u, remap);
    issue_read_array_reset(remap);
    bool open_bus = (sram_w0 == 0xFFFFu && sram_w1 == 0xFFFFu) ||
                    (sram_w0 == 0x0000u && sram_w1 == 0x0000u) ||
                    (sram_w0 == 0x0000u && sram_w1 == 0x0002u) ||
                    (sram_w0 != sram_w2);
    s_bus_cache.save_type_hint = open_bus ? N64P_SAVE_NONE : N64P_SAVE_SRAM_32K;
  }
  /* Auto-detect cartridge ROM capacity (4, 8, 12, 16, 32, 64 MB) via mirror/open-bus scan */
  uint8_t detected_rom_mb = 0u;
  const uint32_t probe_mb_steps[] = {4u, 8u, 12u, 16u, 32u, 64u};
  for (size_t idx = 0u; idx < (sizeof(probe_mb_steps) / sizeof(probe_mb_steps[0])); idx++) {
    uint32_t mb = probe_mb_steps[idx];
    uint32_t probe_addr = 0x10000000u + (mb * 1024u * 1024u);
    uint32_t probe_w0 = read_word32_at(probe_addr, remap);
    if (probe_w0 == w0) {
      uint8_t probe_hdr[64u];
      for (size_t b = 0u; b < sizeof(probe_hdr); b += 4u) {
        uint32_t pw = read_word32_at(probe_addr + (uint32_t)b, remap);
        probe_hdr[b + 0u] = (uint8_t)((pw >> 24) & 0xFFu);
        probe_hdr[b + 1u] = (uint8_t)((pw >> 16) & 0xFFu);
        probe_hdr[b + 2u] = (uint8_t)((pw >> 8) & 0xFFu);
        probe_hdr[b + 3u] = (uint8_t)(pw & 0xFFu);
      }
      if (bus_crc32(probe_hdr, sizeof(probe_hdr)) == crc) {
        detected_rom_mb = (uint8_t)mb;
        break;
      }
    }
    uint16_t exp_ob_hi = (uint16_t)((probe_addr >> 16) & 0xFFFFu);
    uint16_t exp_ob_lo = (uint16_t)(probe_addr & 0xFFFFu);
    uint32_t ob_word = (((uint32_t)exp_ob_hi) << 16) | (uint32_t)exp_ob_lo;
    uint16_t ob_lo0 = exp_ob_lo;
    uint32_t ob_lo_seq0 = (((uint32_t)ob_lo0) << 16) | (uint32_t)(uint16_t)(ob_lo0 + 2u);
    bool is_open_bus = (probe_w0 == ob_word || probe_w0 == 0xFFFFFFFFu || probe_w0 == 0x00000000u);
    if (!is_open_bus && probe_w0 == ob_lo_seq0) {
      uint32_t pw1 = read_word32_at(probe_addr + 4u, remap);
      uint32_t pw2 = read_word32_at(probe_addr + 8u, remap);
      uint32_t ob_lo_seq1 = (((uint32_t)(uint16_t)(ob_lo0 + 4u)) << 16) | (uint32_t)(uint16_t)(ob_lo0 + 6u);
      uint32_t ob_lo_seq2 = (((uint32_t)(uint16_t)(ob_lo0 + 8u)) << 16) | (uint32_t)(uint16_t)(ob_lo0 + 10u);
      if (pw1 == ob_lo_seq1 && pw2 == ob_lo_seq2) {
        is_open_bus = true;
      }
    }
    if (is_open_bus) {
      detected_rom_mb = (uint8_t)mb;
      break;
    }
  }
  issue_read_array_reset(remap);

  uint8_t mb_code = 0u;
  switch (detected_rom_mb) {
    case 4u:  mb_code = 1u; break;
    case 8u:  mb_code = 2u; break;
    case 12u: mb_code = 3u; break;
    case 16u: mb_code = 4u; break;
    case 32u: mb_code = 5u; break;
    case 64u: mb_code = 6u; break;
    default:  mb_code = 0u; break;
  }
  out_rsp->save_type_hint = (uint8_t)((s_bus_cache.save_type_hint & 0x0Fu) | (mb_code << 4));
  return STATUS_OK;
}

uint8_t bus_n64_probe_flash(n64p_flash_probe_rsp_t *out_rsp) {
  bus_n64_init_safe();
  if (out_rsp == NULL) {
    return STATUS_ERR_BAD_REQ;
  }
  memset(out_rsp, 0, sizeof(*out_rsp));

  if (s_bus_cache.last_cart_state != CART_STATE_IDENTIFIED) {
    uint8_t st = CART_STATE_NONE;
    bus_n64_probe_cart_state(&st, NULL, NULL);
    if (st != CART_STATE_IDENTIFIED) {
      out_rsp->read_array_restored = 1u;
      return STATUS_ERR_NO_CART;
    }
  }

  bool remap = (s_bus_cache.remap_pi != 0u);

  uint16_t q0 = read_word16_at(0x10000020u, remap);
  uint16_t q1 = read_word16_at(0x10000022u, remap);
  uint16_t q2 = read_word16_at(0x10000024u, remap);
  if ((q0 & 0xFFu) == 'Q' && (q1 & 0xFFu) == 'R' && (q2 & 0xFFu) == 'Y') {
    uint16_t sz_pow2 = read_word16_at(0x1000004Eu, remap) & 0xFFu;
    uint16_t wb_pow2 = read_word16_at(0x10000054u, remap) & 0xFFu;
    uint16_t blk_cnt_lo = read_word16_at(0x1000005Au, remap) & 0xFFu;
    uint16_t blk_cnt_hi = read_word16_at(0x1000005Cu, remap) & 0xFFu;
    uint16_t blk_sz_lo = read_word16_at(0x1000005Eu, remap) & 0xFFu;
    uint16_t blk_sz_hi = read_word16_at(0x10000060u, remap) & 0xFFu;

    s_bus_cache.cfi_present = 1u;
    s_bus_cache.cfi_id_bytes[0] = (uint8_t)(q0 & 0xFFu);
    s_bus_cache.cfi_id_bytes[1] = (uint8_t)(q1 & 0xFFu);
    s_bus_cache.cfi_id_bytes[2] = (uint8_t)(q2 & 0xFFu);
    s_bus_cache.capacity_bytes = (sz_pow2 >= 16u && sz_pow2 <= 28u) ? (1u << sz_pow2) : 0u;
    uint32_t blk_units = ((uint32_t)blk_sz_hi << 8) | (uint32_t)blk_sz_lo;
    (void)blk_cnt_lo;
    (void)blk_cnt_hi;
    s_bus_cache.erase_block_bytes = blk_units * 256u;
    s_bus_cache.write_buf_bytes = (wb_pow2 > 0u && wb_pow2 <= 12u) ? (1u << wb_pow2) : 0u;
  } else {
    s_bus_cache.cfi_present = 0u;
    memset(s_bus_cache.cfi_id_bytes, 0, sizeof(s_bus_cache.cfi_id_bytes));
    s_bus_cache.capacity_bytes = 0u;
    s_bus_cache.erase_block_bytes = 0u;
    s_bus_cache.write_buf_bytes = 0u;
  }

  issue_read_array_reset(remap);
  out_rsp->read_array_restored = 1u;
  out_rsp->cfi_present = s_bus_cache.cfi_present;
  memcpy(out_rsp->cfi_id_bytes, s_bus_cache.cfi_id_bytes, sizeof(out_rsp->cfi_id_bytes));
  out_rsp->capacity_bytes = s_bus_cache.capacity_bytes;
  out_rsp->erase_block_bytes = s_bus_cache.erase_block_bytes;
  out_rsp->write_buf_bytes = s_bus_cache.write_buf_bytes;
  out_rsp->protected_sectors = s_bus_cache.protected_sectors;
  return STATUS_OK;
}

uint8_t bus_n64_read_range(uint8_t region, uint32_t offset,
                           uint8_t *dst, uint16_t len, uint16_t *out_len) {
  bus_n64_init_safe();
  if (out_len != NULL) {
    *out_len = 0u;
  }
  if (dst == NULL || len == 0u || len > N64P_MAX_PAYLOAD || region > N64P_REGION_FLASHRAM) {
    return STATUS_ERR_BAD_REQ;
  }
  if (s_bus_cache.last_cart_state != CART_STATE_IDENTIFIED) {
    return STATUS_ERR_NO_CART;
  }

  bool remap = (s_bus_cache.remap_pi != 0u);

  if (region == N64P_REGION_EEPROM) {
    if ((offset % 8u) != 0u || (len % 8u) != 0u || (offset + len) > 2048u) {
      return STATUS_ERR_BAD_REQ;
    }
    uint16_t off = 0u;
    while (off < len) {
      uint8_t blk_idx = (uint8_t)((offset + off) / 8u);
      if (!eeprom_read_block8(blk_idx, &dst[off])) {
        return STATUS_ERR_HW_FAIL;
      }
      off = (uint16_t)(off + 8u);
    }
    if (out_len != NULL) {
      *out_len = len;
    }
    return STATUS_OK;
  }

  if (region == N64P_REGION_FLASHRAM) {
    if ((offset + len) > (128u * 1024u)) {
      return STATUS_ERR_BAD_REQ;
    }
    flashram_read_bytes(offset, dst, len, remap);
    issue_read_array_reset(remap);
    if (out_len != NULL) {
      *out_len = len;
    }
    return STATUS_OK;
  }

  uint32_t region_base = (region == N64P_REGION_ROM) ? 0x10000000u : 0x08000000u;
  if (offset > (UINT32_MAX - region_base) || (uint32_t)len > (UINT32_MAX - (region_base + offset))) {
    return STATUS_ERR_BAD_REQ;
  }
  uint32_t base = region_base + offset;
  uint32_t alel_pin = remap ? N64_ALEL_PI_GPIO : N64_ALEL_INIT_GPIO;
  uint32_t aleh_pin = remap ? N64_ALEH_PI_GPIO : N64_ALEH_INIT_GPIO;
  gpio_init(alel_pin);
  gpio_set_dir(alel_pin, GPIO_OUT);
  gpio_init(aleh_pin);
  gpio_set_dir(aleh_pin, GPIO_OUT);
  ensure_ad_pins_init();

  uint32_t cur_hi = 0xFFFFFFFFu;
  bool is_rom = (region == N64P_REGION_ROM);
  uint32_t sys_hz = clock_get_hz(clk_sys);
  uint32_t cpu_us = (sys_hz >= 1000000u) ? (sys_hz / 1000000u) : 125u;
  uint32_t rd_low_cycles = (cpu_us / 2u > 0u) ? (cpu_us / 2u) : 1u;   /* ~500 ns */
  uint32_t rd_high_cycles = (cpu_us / 4u > 0u) ? (cpu_us / 4u) : 1u;  /* ~250 ns */
  uint16_t i = 0u;
  if ((base & 1u) != 0u) {
    uint16_t word = read_word16_at(base - 1u, remap);
    dst[0] = (uint8_t)(word & 0xFFu);
    i = 1u;
  }
  bool need_latch = true;
  while (i < len) {
    uint32_t addr = base + i;
    bool burst_boundary = ((addr & 0x1FFu) == 0u);
    if (!is_rom || need_latch || burst_boundary) {
      uint32_t hi = addr >> 16;
      if (hi != cur_hi) {
        gpio_put(aleh_pin, true);
        gpio_put(alel_pin, true);
        set_ad_bus_output((uint16_t)hi);
        busy_wait_at_least_cycles(cpu_us);
        gpio_put(aleh_pin, false);
        busy_wait_at_least_cycles(cpu_us);
        cur_hi = hi;
      } else {
        gpio_put(alel_pin, true);
      }
      set_ad_bus_output((uint16_t)(addr & 0xFFFFu));
      busy_wait_at_least_cycles(cpu_us);
      gpio_put(alel_pin, false);
      set_ad_bus_input();
      busy_wait_at_least_cycles(rd_high_cycles);
      need_latch = false;
    }

    gpio_put(N64_RD_GPIO, false);
    busy_wait_at_least_cycles(is_rom ? rd_low_cycles : cpu_us);
    uint16_t word = (uint16_t)(gpio_get_all() & 0xFFFFu);
    gpio_put(N64_RD_GPIO, true);
    if (is_rom) {
      busy_wait_at_least_cycles(rd_high_cycles);
    }

    dst[i] = (uint8_t)(word >> 8);
    if ((uint16_t)(i + 1u) < len) {
      dst[i + 1u] = (uint8_t)(word & 0xFFu);
      i = (uint16_t)(i + 2u);
    } else {
      i = (uint16_t)(i + 1u);
    }
  }
  issue_read_array_reset(remap);
  if (out_len != NULL) {
    *out_len = i;
  }
  return STATUS_OK;
}

uint8_t bus_n64_erase_block(bool we_armed, uint8_t region,
                            uint32_t block_offset, uint32_t block_size) {
  if (!we_armed) {
    release_bus_to_safe_idle();
    return STATUS_ERR_LOCKED;
  }
  if (s_bus_cache.last_cart_state != CART_STATE_IDENTIFIED) {
    release_bus_to_safe_idle();
    return STATUS_ERR_NO_CART;
  }
  if (region > N64P_REGION_FLASHRAM || block_size == 0u) {
    return STATUS_ERR_BAD_REQ;
  }

  bool remap = (s_bus_cache.remap_pi != 0u);

  if (region == N64P_REGION_EEPROM) {
    if ((block_offset % 8u) != 0u || (block_size % 8u) != 0u || (block_offset + block_size) > 2048u) {
      return STATUS_ERR_BAD_REQ;
    }
    uint8_t ff_blk[8u] = {0xFFu, 0xFFu, 0xFFu, 0xFFu, 0xFFu, 0xFFu, 0xFFu, 0xFFu};
    for (uint32_t off = 0u; off < block_size; off += 8u) {
      uint8_t blk_idx = (uint8_t)((block_offset + off) / 8u);
      if (!eeprom_write_block8(blk_idx, ff_blk)) {
        return STATUS_ERR_HW_FAIL;
      }
    }
    return STATUS_OK;
  }

  gpio_init(N64P_WE_GPIO);
  gpio_set_dir(N64P_WE_GPIO, GPIO_OUT);
  gpio_put(N64P_WE_GPIO, true);

  if (region == N64P_REGION_FLASHRAM) {
    if ((block_offset + block_size) > (128u * 1024u)) {
      issue_read_array_reset(remap);
      return STATUS_ERR_BAD_REQ;
    }
    uint32_t erase_end = block_offset + block_size;
    for (uint32_t off = block_offset; off < erase_end; off += 128u) {
      flashram_erase_sector(off, remap);
    }
    issue_read_array_reset(remap);
    return STATUS_OK;
  }

  if ((block_size % 2u) != 0u || (block_offset % 2u) != 0u) {
    return STATUS_ERR_BAD_REQ;
  }

  uint32_t base = (region == N64P_REGION_ROM) ? (0x10000000u + block_offset) : (0x08000000u + block_offset);
  if (base < block_offset) {
    return STATUS_ERR_BAD_REQ;
  }

  for (uint32_t off = 0u; off < block_size; off += 2u) {
    write_word16_at(base + off, 0xFFFFu, remap);
  }

  issue_read_array_reset(remap);
  return STATUS_OK;
}

uint8_t bus_n64_write_buf(bool we_armed, uint8_t region,
                          uint32_t offset, const uint8_t *src, uint16_t len) {
  if (!we_armed) {
    release_bus_to_safe_idle();
    return STATUS_ERR_LOCKED;
  }
  if (s_bus_cache.last_cart_state != CART_STATE_IDENTIFIED) {
    release_bus_to_safe_idle();
    return STATUS_ERR_NO_CART;
  }
  if (src == NULL || len == 0u || len > N64P_WRITE_BUF_MAX_BYTES || region > N64P_REGION_FLASHRAM) {
    return STATUS_ERR_BAD_REQ;
  }

  bool remap = (s_bus_cache.remap_pi != 0u);

  if (region == N64P_REGION_EEPROM) {
    if ((offset % 8u) != 0u || (len % 8u) != 0u || (offset + len) > 2048u) {
      return STATUS_ERR_BAD_REQ;
    }
    for (uint16_t off = 0u; off < len; off = (uint16_t)(off + 8u)) {
      uint8_t blk_idx = (uint8_t)((offset + off) / 8u);
      if (!eeprom_write_block8(blk_idx, &src[off])) {
        return STATUS_ERR_HW_FAIL;
      }
    }
    return STATUS_OK;
  }

  gpio_init(N64P_WE_GPIO);
  gpio_set_dir(N64P_WE_GPIO, GPIO_OUT);
  gpio_put(N64P_WE_GPIO, true);

  if (region == N64P_REGION_FLASHRAM) {
    if ((offset % 128u) != 0u || (offset + len) > (128u * 1024u)) {
      issue_read_array_reset(remap);
      return STATUS_ERR_BAD_REQ;
    }
    for (uint16_t off = 0u; off < len; off = (uint16_t)(off + 128u)) {
      uint16_t rem = (uint16_t)(len - off);
      uint16_t chunk = (rem > 128u) ? 128u : rem;
      flashram_write_page128(offset + off, &src[off], chunk, remap);
    }
    issue_read_array_reset(remap);
    return STATUS_OK;
  }

  uint32_t base = (region == N64P_REGION_ROM) ? (0x10000000u + offset) : (0x08000000u + offset);
  if (base < offset) {
    return STATUS_ERR_BAD_REQ;
  }

  uint16_t i = 0u;
  while ((uint16_t)(i + 1u) < len) {
    uint16_t word = (uint16_t)(((uint16_t)src[i] << 8) | (uint16_t)src[i + 1u]);
    write_word16_at(base + i, word, remap);
    i = (uint16_t)(i + 2u);
  }
  if (i < len) {
    uint16_t word = (uint16_t)((uint16_t)src[i] << 8);
    write_word16_at(base + i, word, remap);
    i = (uint16_t)(i + 1u);
  }

  issue_read_array_reset(remap);
  return STATUS_OK;
}
