#include "protocol_handler.h"
#include "bus_n64.h"

#include <string.h>
#include "hardware/gpio.h"
#include "pico/bootrom.h"
#include "pico/time.h"
#include "tusb.h"

#define PROTO_RX_CAP 4200u
#define PROTO_TX_CAP 4128u

static uint8_t s_rx_buf[PROTO_RX_CAP];
static size_t  s_rx_len = 0u;
static uint8_t s_tx_buf[PROTO_TX_CAP];

static uint32_t s_crc32_table[256];
static bool s_crc32_ready = false;

static void crc32_init_table(void) {
  for (uint32_t i = 0u; i < 256u; i++) {
    uint32_t c = i;
    for (uint8_t bit = 0u; bit < 8u; bit++) {
      c = (c & 1u) ? ((c >> 1) ^ 0xEDB88320u) : (c >> 1);
    }
    s_crc32_table[i] = c;
  }
  s_crc32_ready = true;
}

static uint32_t crc32_calc(const uint8_t *data, size_t len) {
  if (!s_crc32_ready) {
    crc32_init_table();
  }
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0u; i < len; i++) {
    crc = s_crc32_table[(crc ^ (uint32_t)data[i]) & 0xFFu] ^ (crc >> 8);
  }
  return crc ^ 0xFFFFFFFFu;
}

static void apply_we_lock_pin(bool armed) {
  gpio_init(N64P_WE_GPIO);
  if (armed) {
    gpio_set_dir(N64P_WE_GPIO, GPIO_OUT);
    gpio_put(N64P_WE_GPIO, true);
  } else {
    gpio_set_dir(N64P_WE_GPIO, GPIO_IN);
    gpio_pull_up(N64P_WE_GPIO);
  }
}

static void disarm_write_internal(proto_state_t *state) {
  state->we_armed = WRITE_LOCK_LOCKED;
  state->arm_deadline_ms = 0u;
  apply_we_lock_pin(false);
}

static void send_response(uint8_t cmd, uint16_t seq, uint8_t status,
                          const void *payload, uint16_t payload_len) {
  if (!tud_vendor_mounted()) {
    return;
  }

  size_t total_payload = 1u + (size_t)payload_len;
  size_t frame_len = sizeof(n64p_pkt_hdr_t) + total_payload;
  if (frame_len > sizeof(s_tx_buf)) {
    return;
  }

  n64p_pkt_hdr_t hdr;
  hdr.magic = N64P_MAGIC;
  hdr.version = N64P_VERSION;
  hdr.cmd = cmd;
  hdr.seq = seq;
  hdr.payload_len = (uint32_t)total_payload;
  hdr.crc32 = 0u;

  memcpy(s_tx_buf, &hdr, sizeof(hdr));
  s_tx_buf[sizeof(hdr)] = status;
  if (payload != NULL && payload_len > 0u &&
      (const uint8_t *)payload != &s_tx_buf[sizeof(hdr) + 1u]) {
    memcpy(&s_tx_buf[sizeof(hdr) + 1u], payload, payload_len);
  }

  uint32_t c = crc32_calc(&s_tx_buf[sizeof(hdr)], total_payload);
  n64p_pkt_hdr_t *out_hdr = (n64p_pkt_hdr_t *)s_tx_buf;
  out_hdr->crc32 = c;

  size_t off = 0u;
  while (off < frame_len && tud_vendor_mounted()) {
    uint32_t avail = tud_vendor_write_available();
    if (avail == 0u) {
      tud_vendor_write_flush();
      tud_task();
      continue;
    }
    uint32_t chunk = (uint32_t)(frame_len - off);
    if (chunk > avail) {
      chunk = avail;
    }
    uint32_t written = tud_vendor_write(&s_tx_buf[off], chunk);
    off += written;
  }
  if (tud_vendor_mounted()) {
    tud_vendor_write_flush();
  }
}

static void handle_packet(proto_state_t *state, uint32_t now_ms,
                          const n64p_pkt_hdr_t *hdr, const uint8_t *payload) {
  state->last_activity_ms = now_ms;
  if (hdr->version != N64P_VERSION || hdr->payload_len > N64P_MAX_PAYLOAD) {
    send_response(hdr->cmd, hdr->seq, STATUS_ERR_BAD_REQ, NULL, 0u);
    return;
  }

  uint32_t expected_crc = crc32_calc(payload, hdr->payload_len);
  if (hdr->crc32 != expected_crc) {
    send_response(hdr->cmd, hdr->seq, STATUS_ERR_CRC_MISM, NULL, 0u);
    return;
  }

  switch (hdr->cmd) {
    case CMD_GET_INFO: {
      n64p_info_rsp_t info;
      memset(&info, 0, sizeof(info));
      info.fw_major = 0u;
      info.fw_minor = 1u;
      info.fw_patch = 0u;
      info.hw_rev = 21u;
      info.cart_state = state->cart_state;
      info.we_armed = state->we_armed;
      info.header_word0 = state->header_word0;
      info.header_crc32 = state->header_crc32;
      send_response(hdr->cmd, hdr->seq, STATUS_OK, &info, (uint16_t)sizeof(info));
      break;
    }

    case CMD_DISARM_WRITE: {
      disarm_write_internal(state);
      send_response(hdr->cmd, hdr->seq, STATUS_OK, NULL, 0u);
      break;
    }

    case CMD_ARM_WRITE: {
      if (hdr->payload_len != sizeof(n64p_arm_write_req_t)) {
        send_response(hdr->cmd, hdr->seq, STATUS_ERR_BAD_REQ, NULL, 0u);
        break;
      }
      n64p_arm_write_req_t req;
      memcpy(&req, payload, sizeof(req));
      if (req.arm_magic != N64P_ARM_MAGIC) {
        send_response(hdr->cmd, hdr->seq, STATUS_ERR_BAD_REQ, NULL, 0u);
        break;
      }
      if (state->cart_state != CART_STATE_IDENTIFIED) {
        send_response(hdr->cmd, hdr->seq, STATUS_ERR_NO_CART, NULL, 0u);
        break;
      }
      if (req.expected_header_crc32 != state->header_crc32) {
        send_response(hdr->cmd, hdr->seq, STATUS_ERR_CRC_MISM, NULL, 0u);
        break;
      }
      uint32_t win_ms = (req.timeout_ms > 0u) ? req.timeout_ms : N64P_DEFAULT_ARM_MS;
      state->we_armed = WRITE_LOCK_ARMED;
      state->arm_deadline_ms = now_ms + win_ms;
      apply_we_lock_pin(true);
      send_response(hdr->cmd, hdr->seq, STATUS_OK, NULL, 0u);
      break;
    }

    case CMD_REBOOT_BOOTSEL: {
      disarm_write_internal(state);
      send_response(hdr->cmd, hdr->seq, STATUS_OK, NULL, 0u);
      tud_vendor_write_flush();
      busy_wait_ms(20u);
      reset_usb_boot(0u, 0u);
      break;
    }

    case CMD_VERIFY_ORIGINAL: {
      n64p_verify_rsp_t rsp;
      uint8_t st = bus_n64_verify_original(&rsp);
      state->cart_state = rsp.cart_state;
      state->header_word0 = rsp.header_word0;
      state->header_crc32 = rsp.header_crc32;
      send_response(hdr->cmd, hdr->seq, st, &rsp, (uint16_t)sizeof(rsp));
      break;
    }

    case CMD_PROBE_FLASH: {
      n64p_flash_probe_rsp_t rsp;
      uint8_t st = bus_n64_probe_flash(&rsp);
      send_response(hdr->cmd, hdr->seq, st, &rsp, (uint16_t)sizeof(rsp));
      break;
    }

    case CMD_READ_RANGE: {
      if (hdr->payload_len != sizeof(n64p_read_range_req_t)) {
        send_response(hdr->cmd, hdr->seq, STATUS_ERR_BAD_REQ, NULL, 0u);
        break;
      }
      n64p_read_range_req_t req;
      memcpy(&req, payload, sizeof(req));
      if (req.length == 0u || req.length > (PROTO_TX_CAP - sizeof(n64p_pkt_hdr_t) - 1u)) {
        send_response(hdr->cmd, hdr->seq, STATUS_ERR_BAD_REQ, NULL, 0u);
        break;
      }
      uint8_t *data_buf = &s_tx_buf[sizeof(n64p_pkt_hdr_t) + 1u];
      uint16_t got_len = 0u;
      uint8_t st = bus_n64_read_range(req.region, req.offset, data_buf, (uint16_t)req.length, &got_len);
      send_response(hdr->cmd, hdr->seq, st, data_buf, got_len);
      break;
    }
      case CMD_ERASE_BLOCK: {
        if (state->cart_state != CART_STATE_IDENTIFIED) {
          disarm_write_internal(state);
          send_response(hdr->cmd, hdr->seq, STATUS_ERR_NO_CART, NULL, 0u);
          break;
        }
        if (state->we_armed != WRITE_LOCK_ARMED) {
          send_response(hdr->cmd, hdr->seq, STATUS_ERR_LOCKED, NULL, 0u);
          break;
        }
        if (hdr->payload_len != sizeof(n64p_erase_block_req_t)) {
          send_response(hdr->cmd, hdr->seq, STATUS_ERR_BAD_REQ, NULL, 0u);
          break;
        }
        n64p_erase_block_req_t ereq;
        memcpy(&ereq, payload, sizeof(ereq));
        uint8_t st = bus_n64_erase_block(true, ereq.region, ereq.block_offset, ereq.block_size);
        send_response(hdr->cmd, hdr->seq, st, NULL, 0u);
        break;
      }

      case CMD_WRITE_BUF: {
        if (state->cart_state != CART_STATE_IDENTIFIED) {
          disarm_write_internal(state);
          send_response(hdr->cmd, hdr->seq, STATUS_ERR_NO_CART, NULL, 0u);
          break;
        }
        if (state->we_armed != WRITE_LOCK_ARMED) {
          send_response(hdr->cmd, hdr->seq, STATUS_ERR_LOCKED, NULL, 0u);
          break;
        }
        if (hdr->payload_len <= sizeof(n64p_write_buf_hdr_t)) {
          send_response(hdr->cmd, hdr->seq, STATUS_ERR_BAD_REQ, NULL, 0u);
          break;
        }
        n64p_write_buf_hdr_t wreq;
        memcpy(&wreq, payload, sizeof(wreq));
        size_t data_len = (size_t)hdr->payload_len - sizeof(n64p_write_buf_hdr_t);
        if (wreq.length != (uint32_t)data_len || data_len > N64P_WRITE_BUF_MAX_BYTES) {
          send_response(hdr->cmd, hdr->seq, STATUS_ERR_BAD_REQ, NULL, 0u);
          break;
        }
        uint8_t st = bus_n64_write_buf(true, wreq.region, wreq.offset,
                                       payload + sizeof(n64p_write_buf_hdr_t),
                                       (uint16_t)data_len);
        send_response(hdr->cmd, hdr->seq, st, NULL, 0u);
        break;
      }

    default: {
      send_response(hdr->cmd, hdr->seq, STATUS_ERR_BAD_REQ, NULL, 0u);
      break;
    }
  }
}

void proto_init(proto_state_t *state, uint32_t now_ms) {
  (void)now_ms;
  memset(state, 0, sizeof(*state));
  s_rx_len = 0u;
  disarm_write_internal(state);
  bus_n64_probe_cart_state(&state->cart_state, &state->header_word0, &state->header_crc32);
}

void proto_tick(proto_state_t *state, uint32_t now_ms) {
  if (state->we_armed == WRITE_LOCK_ARMED) {
    int32_t diff = (int32_t)(now_ms - state->arm_deadline_ms);
    if (diff >= 0 || state->cart_state != CART_STATE_IDENTIFIED) {
      disarm_write_internal(state);
    }
  }
}

void proto_on_usb_disconnect(proto_state_t *state) {
  s_rx_len = 0u;
  disarm_write_internal(state);
}

void proto_task(proto_state_t *state, uint32_t now_ms) {
  proto_tick(state, now_ms);

  if (!tud_vendor_mounted()) {
    s_rx_len = 0u;
    return;
  }

  while (tud_vendor_available() > 0u && s_rx_len < sizeof(s_rx_buf)) {
    uint32_t n = tud_vendor_read(&s_rx_buf[s_rx_len], (uint32_t)(sizeof(s_rx_buf) - s_rx_len));
    if (n == 0u) {
      break;
    }
    s_rx_len += (size_t)n;
  }

  while (s_rx_len >= sizeof(n64p_pkt_hdr_t)) {
    /* Resynchronize to N64P_MAGIC if stream is misaligned */
    uint32_t magic_le = 0u;
    memcpy(&magic_le, s_rx_buf, sizeof(magic_le));
    if (magic_le != N64P_MAGIC) {
      memmove(s_rx_buf, s_rx_buf + 1u, s_rx_len - 1u);
      s_rx_len -= 1u;
      continue;
    }

    n64p_pkt_hdr_t hdr;
    memcpy(&hdr, s_rx_buf, sizeof(hdr));
    if (hdr.payload_len > N64P_MAX_PAYLOAD) {
      send_response(hdr.cmd, hdr.seq, STATUS_ERR_BAD_REQ, NULL, 0u);
      memmove(s_rx_buf, s_rx_buf + sizeof(hdr), s_rx_len - sizeof(hdr));
      s_rx_len -= sizeof(hdr);
      continue;
    }

    size_t frame_len = sizeof(n64p_pkt_hdr_t) + (size_t)hdr.payload_len;
    if (s_rx_len < frame_len) {
      break;
    }

    handle_packet(state, now_ms, &hdr, &s_rx_buf[sizeof(n64p_pkt_hdr_t)]);
    size_t rem = s_rx_len - frame_len;
    if (rem > 0u) {
      memmove(s_rx_buf, &s_rx_buf[frame_len], rem);
    }
    s_rx_len = rem;
  }
}
