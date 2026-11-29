#include <stdint.h>
#include <string.h>

#include "pico/unique_id.h"
#include "tusb.h"

/* Clean-room Vendor-only bulk identity (no MSC auto-mount by default) */
#define USB_VID 0x2E8Au
#define USB_PID 0x4A64u
#define USB_BCD 0x0200u

enum {
  ITF_NUM_VENDOR = 0,
  ITF_NUM_TOTAL
};

enum {
  EPNUM_VENDOR_OUT = 0x01u,
  EPNUM_VENDOR_IN  = 0x81u
};

#define CONFIG_TOTAL_LEN (TUD_CONFIG_DESC_LEN + TUD_VENDOR_DESC_LEN)

static tusb_desc_device_t const desc_device = {
  .bLength            = sizeof(tusb_desc_device_t),
  .bDescriptorType    = TUSB_DESC_DEVICE,
  .bcdUSB             = USB_BCD,
  .bDeviceClass       = TUSB_CLASS_VENDOR_SPECIFIC,
  .bDeviceSubClass    = 0x00u,
  .bDeviceProtocol    = 0x00u,
  .bMaxPacketSize0    = CFG_TUD_ENDPOINT0_SIZE,
  .idVendor           = USB_VID,
  .idProduct          = USB_PID,
  .bcdDevice          = 0x0100u,
  .iManufacturer      = 0x01u,
  .iProduct           = 0x02u,
  .iSerialNumber      = 0x03u,
  .bNumConfigurations = 0x01u
};

uint8_t const *tud_descriptor_device_cb(void) {
  return (uint8_t const *)&desc_device;
}

static uint8_t const desc_fs_configuration[] = {
  /* Config number, interface count, string index, total length, attribute, power in mA */
  TUD_CONFIG_DESCRIPTOR(1, ITF_NUM_TOTAL, 0, CONFIG_TOTAL_LEN, 0x00u, 100),
  /* Interface number, string index, EP Out & EP In address, EP size */
  TUD_VENDOR_DESCRIPTOR(ITF_NUM_VENDOR, 0, EPNUM_VENDOR_OUT, EPNUM_VENDOR_IN, 64)
};

uint8_t const *tud_descriptor_configuration_cb(uint8_t index) {
  (void)index;
  return desc_fs_configuration;
}

static char serial_str[2 * PICO_UNIQUE_BOARD_ID_SIZE_BYTES + 1];

static char const *string_desc_arr[] = {
  (const char[]){0x09, 0x04}, /* 0: English (0x0409) */
  "CanC-Code",                /* 1: Manufacturer */
  "Pico Aurox Cart CFW",      /* 2: Product */
  serial_str                  /* 3: Unique flash serial */
};

static uint16_t _desc_str[32];

uint16_t const *tud_descriptor_string_cb(uint8_t index, uint16_t langid) {
  (void)langid;

  if (serial_str[0] == '\0') {
    pico_get_unique_board_id_string(serial_str, sizeof(serial_str));
  }

  uint8_t chr_count = 0;
  if (index == 0) {
    memcpy(&_desc_str[1], string_desc_arr[0], 2);
    chr_count = 1;
  } else {
    size_t count = sizeof(string_desc_arr) / sizeof(string_desc_arr[0]);
    if (index >= count) {
      return NULL;
    }
    const char *str = string_desc_arr[index];
    size_t len = strlen(str);
    if (len > 31u) {
      len = 31u;
    }
    for (size_t i = 0; i < len; i++) {
      _desc_str[1 + i] = (uint8_t)str[i];
    }
    chr_count = (uint8_t)len;
  }

  _desc_str[0] = (uint16_t)((TUSB_DESC_STRING << 8) | (2u * chr_count + 2u));
  return _desc_str;
}
