#pragma once

#include <stdbool.h>
#include <stdint.h>
#include "protocol.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct proto_state_s {
  uint8_t  cart_state;
  uint8_t  we_armed;
  uint32_t header_word0;
  uint32_t header_crc32;
  uint32_t arm_deadline_ms;
  uint32_t last_activity_ms;
} proto_state_t;

void proto_init(proto_state_t *state, uint32_t now_ms);
void proto_tick(proto_state_t *state, uint32_t now_ms);
void proto_on_usb_disconnect(proto_state_t *state);
void proto_task(proto_state_t *state, uint32_t now_ms);

#ifdef __cplusplus
}
#endif
