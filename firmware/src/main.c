#include <stdbool.h>
#include <stdint.h>

#include "pico/stdlib.h"
#include "pico/bootrom.h"
#include "hardware/gpio.h"
#include "tusb.h"
#include "protocol.h"
#include "protocol_handler.h"

static proto_state_t g_proto_state;

static void init_status_led(void) {
  gpio_init(N64P_LED_GPIO);
  gpio_set_dir(N64P_LED_GPIO, GPIO_OUT);
  gpio_put(N64P_LED_GPIO, false);
}

void tud_umount_cb(void) {
  proto_on_usb_disconnect(&g_proto_state);
}

int main(void) {
  uint32_t boot_ms = to_ms_since_boot(get_absolute_time());

  /* Lock /WE (GPIO 18) first as input + pull-up before any peripheral or USB bring-up */
  proto_init(&g_proto_state, boot_ms);
  init_status_led();

  /* Boot safely with no cartridge inserted; do not halt on missing cart */
  tusb_init();

  uint32_t last_blink_ms = boot_ms;
  bool led_on = false;

  while (true) {
    uint32_t now_ms = to_ms_since_boot(get_absolute_time());
    tud_task();
    proto_task(&g_proto_state, now_ms);

    uint32_t interval_ms = (g_proto_state.we_armed == WRITE_LOCK_ARMED)
                             ? 90u
                             : (tud_mounted() ? 750u : 200u);
    if ((now_ms - last_blink_ms) >= interval_ms) {
      last_blink_ms = now_ms;
      led_on = !led_on;
      gpio_put(N64P_LED_GPIO, led_on);
    }
  }
}
