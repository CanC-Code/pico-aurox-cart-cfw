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

int bulk_xfer_raw(int fd, unsigned int ep, uint8_t *data, unsigned int len, unsigned int timeout_ms) {
  usbdevfs_bulktransfer bulk{};
  bulk.ep = ep;
  bulk.len = len;
  bulk.timeout = timeout_ms;
  bulk.data = data;
  int rc = ioctl(fd, USBDEVFS_BULK, &bulk);
  return (rc < 0) ? -errno : rc;
}

bool validate_uf2_buffer(const uint8_t *buf, size_t len, uint32_t &out_blocks) {
  if (buf == nullptr || len < 512u || (len % 512u) != 0u) {
    return false;
  }
  uint32_t total = static_cast<uint32_t>(len / 512u);
  for (uint32_t i = 0u; i < total; ++i) {
    const uint8_t *blk = buf + (static_cast<size_t>(i) * 512u);
    uint32_t m0 = 0u, m1 = 0u, payload_size = 0u, block_no = 0u, num_blocks = 0u, family_id = 0u, end_m = 0u;
    std::memcpy(&m0, blk + 0u, 4u);
    std::memcpy(&m1, blk + 4u, 4u);
    std::memcpy(&payload_size, blk + 16u, 4u);
    std::memcpy(&block_no, blk + 20u, 4u);
    std::memcpy(&num_blocks, blk + 24u, 4u);
    std::memcpy(&family_id, blk + 28u, 4u);
    std::memcpy(&end_m, blk + 508u, 4u);
    if (m0 != 0x0A324655u || m1 != 0x9E5D5157u || end_m != 0x0AB16F30u) {
      return false;
    }
    if (payload_size == 0u || payload_size > 476u || block_no != i || num_blocks != total) {
      return false;
    }
    if (family_id != 0xE48BFF56u) {
      return false;
    }
  }
  out_blocks = total;
  return true;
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

  thread_local std::vector<uint8_t> buf; if (buf.size() < static_cast<size_t>(length)) { buf.resize(static_cast<size_t>(length)); }
  bool is_out = ((static_cast<uint32_t>(endpoint) & 0x80u) == 0u);
  if (is_out) {
    env->GetByteArrayRegion(buffer_arr, 0, length,
                            reinterpret_cast<jbyte *>(buf.data()));
  }

  int rc = bulk_xfer_raw(
      fd,
      static_cast<unsigned int>(endpoint & 0xFF),
      buf.data(),
      static_cast<unsigned int>(length),
      static_cast<unsigned int>(timeout_ms > 0 ? timeout_ms : 1000));
  if (rc < 0) {
    return rc;
  }

  if (!is_out && rc > 0) {
    env->SetByteArrayRegion(buffer_arr, 0, rc,
                            reinterpret_cast<const jbyte *>(buf.data()));
  }
  return rc;
}

JNIEXPORT jint JNICALL
Java_com_auroxaddon_app_NativeUsbBridge_flashBootselUf2(
    JNIEnv *env,
    jobject /* thiz */,
    jint fd,
    jint interface_number,
    jint ep_out,
    jint ep_in,
    jbyteArray uf2_arr) {
  if (fd < 0 || uf2_arr == nullptr) {
    return -EINVAL;
  }
  jsize total_len = env->GetArrayLength(uf2_arr);
  if (total_len <= 0) {
    return -EINVAL;
  }

  std::vector<uint8_t> uf2(static_cast<size_t>(total_len), 0u);
  env->GetByteArrayRegion(uf2_arr, 0, total_len, reinterpret_cast<jbyte *>(uf2.data()));

  uint32_t total_blocks = 0u;
  if (!validate_uf2_buffer(uf2.data(), uf2.size(), total_blocks)) {
    return -EBADMSG;
  }

  unsigned int intf = static_cast<unsigned int>(interface_number);
  ioctl(fd, USBDEVFS_DISCONNECT, &intf);
  if (ioctl(fd, USBDEVFS_CLAIMINTERFACE, &intf) < 0) {
    return -errno;
  }

  int result = 0;
  uint32_t base_lba = 0x00000100u;

  for (uint32_t blk_idx = 0u; blk_idx < total_blocks; ++blk_idx) {
    uint32_t tag = 0x55463200u + blk_idx;
    uint32_t lba = base_lba + blk_idx;

    uint8_t cbw[31]{};
    cbw[0] = 0x55u; cbw[1] = 0x53u; cbw[2] = 0x42u; cbw[3] = 0x43u; /* "USBC" */
    std::memcpy(&cbw[4], &tag, 4u);
    uint32_t xfer_len = 512u;
    std::memcpy(&cbw[8], &xfer_len, 4u);
    cbw[12] = 0x00u; /* Data-Out */
    cbw[13] = 0x00u; /* LUN 0 */
    cbw[14] = 0x0Au; /* SCSI WRITE(10) CDB len = 10 */
    cbw[15] = 0x2Au; /* WRITE(10) opcode */
    cbw[17] = static_cast<uint8_t>((lba >> 24) & 0xFFu);
    cbw[18] = static_cast<uint8_t>((lba >> 16) & 0xFFu);
    cbw[19] = static_cast<uint8_t>((lba >> 8) & 0xFFu);
    cbw[20] = static_cast<uint8_t>(lba & 0xFFu);
    cbw[22] = 0x00u;
    cbw[23] = 0x01u; /* 1 sector (512 bytes) */

    int rc = bulk_xfer_raw(fd, static_cast<unsigned int>(ep_out & 0xFF), cbw, 31u, 2000u);
    if (rc != 31) {
      result = (rc < 0) ? rc : -EIO;
      break;
    }

    uint8_t *sector_ptr = uf2.data() + (static_cast<size_t>(blk_idx) * 512u);
    rc = bulk_xfer_raw(fd, static_cast<unsigned int>(ep_out & 0xFF), sector_ptr, 512u, 2000u);
    if (rc != 512) {
      result = (rc < 0) ? rc : -EIO;
      break;
    }

    uint8_t csw[13]{};
    rc = bulk_xfer_raw(fd, static_cast<unsigned int>(ep_in & 0xFF), csw, 13u, 2000u);
    if (rc != 13) {
      /* On the final UF2 block, RP2040 bootrom immediately resets into the new firmware */
      if (blk_idx + 1u == total_blocks) {
        result = static_cast<int>(total_blocks);
        break;
      }
      result = (rc < 0) ? rc : -EIO;
      break;
    }
    if (csw[0] != 0x55u || csw[1] != 0x53u || csw[2] != 0x42u || csw[3] != 0x53u || csw[12] != 0x00u) {
      result = -EPROTO;
      break;
    }
    result = static_cast<int>(blk_idx + 1u);
  }

  ioctl(fd, USBDEVFS_RELEASEINTERFACE, &intf);
  return result;
}

}  // extern "C"
