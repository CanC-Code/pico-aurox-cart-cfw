#include <stdbool.h>
#include <stdint.h>

#include "pico/stdlib.h"
#include "pico/bootrom.h"
#include "hardware/gpio.h"
#include "hardware/pwm.h"
#include "tusb.h"
#include "protocol.h"
#include "protocol_handler.h"

static proto_state_t g_proto_state;
static uint s_led_pwm_slice = 0u;
static uint s_led_pwm_chan = 0u;

static void init_status_led_pwm(void) {
  gpio_set_function(N64P_LED_GPIO, GPIO_FUNC_PWM);
  s_led_pwm_slice = pwm_gpio_to_slice_num(N64P_LED_GPIO);
  s_led_pwm_chan = pwm_gpio_to_channel(N64P_LED_GPIO);

  pwm_config cfg = pwm_get_default_config();
  pwm_config_set_clkdiv(&cfg, 4.0f);
  pwm_config_set_wrap(&cfg, 65535u);
  pwm_init(s_led_pwm_slice, &cfg, true);
  pwm_set_chan_level(s_led_pwm_slice, s_led_pwm_chan, 0u);
}

static void set_status_led_brightness(uint16_t linear_level) {
  /* Gamma-2.0 curve so low brightness levels dim smoothly to the human eye */
  uint32_t scaled = ((uint32_t)linear_level * (uint32_t)linear_level) >> 16;
  pwm_set_chan_level(s_led_pwm_slice, s_led_pwm_chan, (uint16_t)scaled);
}

void tud_umount_cb(void) {
  proto_on_usb_disconnect(&g_proto_state);
}

int main(void) {
  uint32_t boot_ms = to_ms_since_boot(get_absolute_time());

  /* Lock /WE (GPIO 18) first as input + pull-up before any peripheral or USB bring-up */
  proto_init(&g_proto_state, boot_ms);
  init_status_led_pwm();

  /* Boot safely with no cartridge inserted; do not halt on missing cart */
  tusb_init();

  while (true) {
    uint32_t now_ms = to_ms_since_boot(get_absolute_time());
    tud_task();
    proto_task(&g_proto_state, now_ms);

    uint16_t target_level = 0u;
    if (g_proto_state.we_armed == WRITE_LOCK_ARMED) {
      /* High-visibility rapid strobe when /WE write lock is armed */
      target_level = (((now_ms / 90u) & 1u) != 0u) ? 65535u : 0u;
    } else if (!tud_mounted()) {
      /* Medium pulse while waiting for USB host enumeration */
      target_level = (((now_ms / 200u) & 1u) != 0u) ? 36000u : 2000u;
    } else if (g_proto_state.last_activity_ms != 0u &&
               (now_ms - g_proto_state.last_activity_ms) < 70u) {
      /* Crisp activity pulse during live USB/bus transfers */
      target_level = 58000u;
    } else if (g_proto_state.cart_state == CART_STATE_IDENTIFIED) {
      /* Calm, low-glare steady glow when cartridge is seated and /WE is locked safe */
      target_level = 28000u;
    } else {
      /* Smooth breathing fade (idle / no cartridge inserted) */
      uint32_t phase = now_ms % 2400u;
      uint32_t tri = (phase < 1200u) ? phase : (2400u - phase);
      target_level = (uint16_t)(9000u + (tri * 24000u) / 1200u);
    }
    set_status_led_brightness(target_level);
  }
}
