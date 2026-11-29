#include "bus_n64.h"

#include <string.h>
#include "hardware/gpio.h"

/* Ensure /WE (GPIO 18) and /RD (GPIO 19) start in safe states without cart */
void bus_n64_init_safe(void) {
  gpio_init(N64P_WE_GPIO);
  gpio_set_dir(N64P_WE_GPIO, GPIO_IN);
  gpio_pull_up(N64P_WE_GPIO);

  gpio_init(19u);
  gpio_set_dir(19u, GPIO_OUT);
  gpio_put(19u, true);
}

void bus_n64_probe_cart_state(uint8_t *out_cart_state,
                              uint32_t *out_header_word0,
                              uint32_t *out_header_crc32) {
  bus_n64_init_safe();
  if (out_cart_state != NULL) {
    *out_cart_state = CART_STATE_NONE;
  }
  if (out_header_word0 != NULL) {
    *out_header_word0 = 0u;
  }
  if (out_header_crc32 != NULL) {
    *out_header_crc32 = 0u;
  }
}

uint8_t bus_n64_verify_original(n64p_verify_rsp_t *out_rsp) {
  bus_n64_init_safe();
  if (out_rsp == NULL) {
    return STATUS_ERR_BAD_REQ;
  }
  memset(out_rsp, 0, sizeof(*out_rsp));
  out_rsp->cart_state = CART_STATE_NONE;
  return STATUS_ERR_NO_CART;
}

uint8_t bus_n64_probe_flash(n64p_flash_probe_rsp_t *out_rsp) {
  bus_n64_init_safe();
  if (out_rsp == NULL) {
    return STATUS_ERR_BAD_REQ;
  }
  memset(out_rsp, 0, sizeof(*out_rsp));
  out_rsp->read_array_restored = 1u;
  return STATUS_ERR_NO_CART;
}

uint8_t bus_n64_read_range(uint8_t region, uint32_t offset,
                           uint8_t *dst, uint16_t len, uint16_t *out_len) {
  (void)region;
  (void)offset;
  (void)dst;
  bus_n64_init_safe();
  if (out_len != NULL) {
    *out_len = 0u;
  }
  if (len == 0u || len > N64P_MAX_PAYLOAD) {
    return STATUS_ERR_BAD_REQ;
  }
  return STATUS_ERR_NO_CART;
}
