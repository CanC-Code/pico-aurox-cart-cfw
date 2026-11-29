#include <stdbool.h>
#include <stdint.h>

#include "pico/stdlib.h"
#include "pico/bootrom.h"
#include "hardware/gpio.h"
#include "tusb.h"

enum {
  WE_PIN  = 18u,
  LED_PIN = 26u,
};

static void lock_we_pin_default(void) {
  gpio_init(WE_PIN);
  gpio_set_dir(WE_PIN, GPIO_IN);
  gpio_pull_up(WE_PIN);
}

static void init_status_led(void) {
  gpio_init(LED_PIN);
  gpio_set_dir(LED_PIN, GPIO_OUT);
  gpio_put(LED_PIN, false);
}

int main(void) {
  /* Lock /WE first before any peripheral or bus bring-up */
  lock_we_pin_default();
  init_status_led();

  /* Boot safely with no cartridge inserted; do not halt on missing cart */
  tusb_init();

  uint32_t last_blink_ms = to_ms_since_boot(get_absolute_time());
  bool led_on = false;

  while (true) {
    tud_task();

    uint32_t now_ms = to_ms_since_boot(get_absolute_time());
    uint32_t interval_ms = tud_mounted() ? 750u : 200u;
    if ((now_ms - last_blink_ms) >= interval_ms) {
      last_blink_ms = now_ms;
      led_on = !led_on;
      gpio_put(LED_PIN, led_on);
    }
  }
}
