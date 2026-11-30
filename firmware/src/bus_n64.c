#include "pico/time.h"
#include "bus_n64.h"

#include <string.h>
#include "hardware/gpio.h"

enum {
  N64_RD_GPIO        = 19u,
  N64_CIC_DCLK_GPIO  = 20u,
  N64_CIC_DIO_GPIO   = 21u,
  N64_COLD_RST_GPIO  = 22u,
  N64_EEPROM_DAT_PIN = 24u,
  N64_EEPROM_CLK_PIN = 25u,
  N64_ALEL_INIT_GPIO = 17u,
  N64_ALEH_INIT_GPIO = 28u,
  N64_ALEL_PI_GPIO   = 16u,
  N64_ALEH_PI_GPIO   = 17u,
  N64_HDR_MAGIC_BE   = 0x80371240u,
  N64_DEFAULT_BLK_SZ = 4096u,
};

typedef struct bus_cache_s {
  bool     has_cached_probe;
  uint8_t  remap_pi;
  uint8_t  last_cart_state;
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

static void set_ad_bus_input(void) {
  for (uint32_t pin = 0u; pin < 16u; pin++) {
    gpio_init(pin);
    gpio_set_dir(pin, GPIO_IN);
    gpio_disable_pulls(pin);
  }
}

static void set_ad_bus_output(uint16_t word) {
  uint32_t mask = ((uint32_t)word) & 0xFFFFu;
  for (uint32_t pin = 0u; pin < 16u; pin++) {
    gpio_init(pin);
    gpio_set_dir(pin, GPIO_OUT);
  }
  gpio_put_masked(0x0000FFFFu, mask);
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
  gpio_put(alel_pin, false);

  gpio_init(aleh_pin);
  gpio_set_dir(aleh_pin, GPIO_OUT);
  gpio_put(aleh_pin, false);

  /* Upper 16-bit address word on ALEH */
  set_ad_bus_output((uint16_t)(addr >> 16));
  gpio_put(aleh_pin, true);
  busy_wait_us(1u);
  gpio_put(aleh_pin, false);

  /* Lower 16-bit address word on ALEL */
  set_ad_bus_output((uint16_t)(addr & 0xFFFFu));
  gpio_put(alel_pin, true);
  busy_wait_us(1u);
  gpio_put(alel_pin, false);

  set_ad_bus_input();
}

static uint16_t read_word16_at(uint32_t addr, bool remap_pi) {
  latch_address_32(addr, remap_pi);
  gpio_put(N64_RD_GPIO, false);
  busy_wait_us(1u);
  uint16_t val = (uint16_t)(gpio_get_all() & 0xFFFFu);
  gpio_put(N64_RD_GPIO, true);
  return val;
}

static void write_word16_at(uint32_t addr, uint16_t word, bool remap_pi) {
  gpio_put(N64_RD_GPIO, true);
  latch_address_32(addr, remap_pi);
  set_ad_bus_output(word);
  gpio_put(N64P_WE_GPIO, false);
  busy_wait_us(2u);
  gpio_put(N64P_WE_GPIO, true);
  busy_wait_us(1u);
  set_ad_bus_input();
}

static uint32_t read_word32_at(uint32_t addr, bool remap_pi) {
  uint16_t hi = read_word16_at(addr, remap_pi);
  uint16_t lo = read_word16_at(addr + 2u, remap_pi);
  return (((uint32_t)hi) << 16) | (uint32_t)lo;
}

static void issue_read_array_reset(bool remap_pi) {
  /* Return flash/cartridge bus to read-array mode before releasing to safe idle */
  (void)read_word16_at(0x10000000u, remap_pi);
  release_bus_to_safe_idle();
}

void bus_n64_init_safe(void) {
  release_bus_to_safe_idle();

  gpio_init(N64_CIC_DCLK_GPIO);
  gpio_set_dir(N64_CIC_DCLK_GPIO, GPIO_IN);
  gpio_pull_up(N64_CIC_DCLK_GPIO);

  gpio_init(N64_CIC_DIO_GPIO);
  gpio_set_dir(N64_CIC_DIO_GPIO, GPIO_IN);
  gpio_pull_up(N64_CIC_DIO_GPIO);

  gpio_init(N64_COLD_RST_GPIO);
  gpio_set_dir(N64_COLD_RST_GPIO, GPIO_IN);
  gpio_pull_up(N64_COLD_RST_GPIO);
}

void bus_n64_probe_cart_state(uint8_t *out_cart_state,
                              uint32_t *out_header_word0,
                              uint32_t *out_header_crc32) {
  bus_n64_init_safe();

  bool remap = false;
  uint32_t w0 = read_word32_at(0x10000000u, false);
  if (w0 != N64_HDR_MAGIC_BE) {
    uint32_t w0_remap = read_word32_at(0x10000000u, true);
    if (w0_remap == N64_HDR_MAGIC_BE) {
      w0 = w0_remap;
      remap = true;
    }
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
    /* Do not block or halt on missing/unrecognized cart; report CART_STATE_NONE */
    s_bus_cache.remap_pi = 0u;
    s_bus_cache.last_cart_state = CART_STATE_NONE;
    s_bus_cache.last_header_word0 = 0u;
    s_bus_cache.last_header_crc32 = 0u;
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

  /* Read-only CFI query signature check at word offsets 0x10..0x12 ('Q','R','Y') */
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
  if (dst == NULL || len == 0u || len > N64P_MAX_PAYLOAD || region > 1u) {
    return STATUS_ERR_BAD_REQ;
  }
  if (s_bus_cache.last_cart_state != CART_STATE_IDENTIFIED) {
    return STATUS_ERR_NO_CART;
  }

  bool remap = (s_bus_cache.remap_pi != 0u);
  uint32_t base = (region == 0u) ? (0x10000000u + offset) : (0x08000000u + offset);
  uint16_t i = 0u;
  while ((uint16_t)(i + 1u) < len) {
    uint16_t word = read_word16_at(base + i, remap);
    dst[i] = (uint8_t)(word >> 8);
    dst[i + 1u] = (uint8_t)(word & 0xFFu);
    i = (uint16_t)(i + 2u);
  }
  if (i < len) {
    uint16_t word = read_word16_at(base + i, remap);
    dst[i] = (uint8_t)(word >> 8);
    i = (uint16_t)(i + 1u);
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
  if (region > 1u || block_size == 0u || (block_size % 2u) != 0u || (block_offset % 2u) != 0u) {
    return STATUS_ERR_BAD_REQ;
  }

  bool remap = (s_bus_cache.remap_pi != 0u);
  uint32_t base = (region == 0u) ? (0x10000000u + block_offset) : (0x08000000u + block_offset);
  if (base < block_offset) {
    return STATUS_ERR_BAD_REQ;
  }

  gpio_init(N64P_WE_GPIO);
  gpio_set_dir(N64P_WE_GPIO, GPIO_OUT);
  gpio_put(N64P_WE_GPIO, true);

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
  if (src == NULL || len == 0u || len > N64P_WRITE_BUF_MAX_BYTES || region > 1u) {
    return STATUS_ERR_BAD_REQ;
  }

  bool remap = (s_bus_cache.remap_pi != 0u);
  uint32_t base = (region == 0u) ? (0x10000000u + offset) : (0x08000000u + offset);
  if (base < offset) {
    return STATUS_ERR_BAD_REQ;
  }

  gpio_init(N64P_WE_GPIO);
  gpio_set_dir(N64P_WE_GPIO, GPIO_OUT);
  gpio_put(N64P_WE_GPIO, true);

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
