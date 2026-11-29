#include <jni.h>
#include <cstdint>
#include <cstring>
#include <vector>
#include <errno.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>

#include "protocol.h"

namespace {

uint32_t crc32_ieee(const uint8_t *data, size_t len) {
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0; i < len; ++i) {
    crc ^= static_cast<uint32_t>(data[i]);
    for (int b = 0; b < 8; ++b) {
      if (crc & 1u) {
        crc = (crc >> 1) ^ 0xEDB88320u;
      } else {
        crc >>= 1;
      }
    }
  }
  return crc ^ 0xFFFFFFFFu;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_auroxaddon_app_NativeUsbBridge_claimInterface(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jint fd,
    jint interface_number) {
  if (fd < 0 || interface_number < 0) {
    return -EINVAL;
  }
  unsigned int intf = static_cast<unsigned int>(interface_number);
  int rc = ioctl(fd, USBDEVFS_CLAIMINTERFACE, &intf);
  return (rc < 0) ? -errno : 0;
}

JNIEXPORT jint JNICALL
Java_com_auroxaddon_app_NativeUsbBridge_releaseInterface(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jint fd,
    jint interface_number) {
  if (fd < 0 || interface_number < 0) {
    return -EINVAL;
  }
  unsigned int intf = static_cast<unsigned int>(interface_number);
  int rc = ioctl(fd, USBDEVFS_RELEASEINTERFACE, &intf);
  return (rc < 0) ? -errno : 0;
}

JNIEXPORT jbyteArray JNICALL
Java_com_auroxaddon_app_NativeUsbBridge_buildPacket(
    JNIEnv *env,
    jobject /* thiz */,
    jint cmd,
    jint seq,
    jbyteArray payload_arr) {
  jsize payload_len = 0;
  if (payload_arr != nullptr) {
    payload_len = env->GetArrayLength(payload_arr);
  }
  if (payload_len < 0 || static_cast<uint32_t>(payload_len) > N64P_MAX_PAYLOAD) {
    return nullptr;
  }

  std::vector<uint8_t> payload(static_cast<size_t>(payload_len), 0u);
  if (payload_len > 0 && payload_arr != nullptr) {
    env->GetByteArrayRegion(payload_arr, 0, payload_len,
                            reinterpret_cast<jbyte *>(payload.data()));
  }

  n64p_pkt_hdr_t hdr{};
  hdr.magic = N64P_MAGIC;
  hdr.version = N64P_VERSION;
  hdr.cmd = static_cast<uint8_t>(cmd & 0xFF);
  hdr.seq = static_cast<uint16_t>(seq & 0xFFFF);
  hdr.payload_len = static_cast<uint32_t>(payload_len);
  hdr.crc32 = crc32_ieee(payload.data(), payload.size());

  std::vector<uint8_t> frame(sizeof(hdr) + payload.size(), 0u);
  std::memcpy(frame.data(), &hdr, sizeof(hdr));
  if (!payload.empty()) {
    std::memcpy(frame.data() + sizeof(hdr), payload.data(), payload.size());
  }

  jbyteArray out = env->NewByteArray(static_cast<jsize>(frame.size()));
  if (out != nullptr) {
    env->SetByteArrayRegion(out, 0, static_cast<jsize>(frame.size()),
                            reinterpret_cast<const jbyte *>(frame.data()));
  }
  return out;
}

JNIEXPORT jint JNICALL
Java_com_auroxaddon_app_NativeUsbBridge_bulkTransfer(
    JNIEnv *env,
    jobject /* thiz */,
    jint fd,
    jint endpoint,
    jbyteArray buffer_arr,
    jint length,
    jint timeout_ms) {
  if (fd < 0 || buffer_arr == nullptr || length <= 0) {
    return -EINVAL;
  }
  jsize arr_len = env->GetArrayLength(buffer_arr);
  if (length > arr_len) {
    return -EINVAL;
  }

  std::vector<uint8_t> buf(static_cast<size_t>(length), 0u);
  bool is_out = ((static_cast<uint32_t>(endpoint) & 0x80u) == 0u);
  if (is_out) {
    env->GetByteArrayRegion(buffer_arr, 0, length,
                            reinterpret_cast<jbyte *>(buf.data()));
  }

  usbdevfs_bulktransfer bulk{};
  bulk.ep = static_cast<unsigned int>(endpoint & 0xFF);
  bulk.len = static_cast<unsigned int>(length);
  bulk.timeout = static_cast<unsigned int>(timeout_ms > 0 ? timeout_ms : 1000);
  bulk.data = buf.data();

  int rc = ioctl(fd, USBDEVFS_BULK, &bulk);
  if (rc < 0) {
    return -errno;
  }

  if (!is_out && rc > 0) {
    env->SetByteArrayRegion(buffer_arr, 0, rc,
                            reinterpret_cast<const jbyte *>(buf.data()));
  }
  return rc;
}

}  // extern "C"
