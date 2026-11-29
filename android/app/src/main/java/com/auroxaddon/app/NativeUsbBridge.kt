package com.auroxaddon.app

object NativeUsbBridge {
  init {
    System.loadLibrary("n64p_jni")
  }

  const val CMD_GET_INFO: Int = 0x01
  const val CMD_VERIFY_ORIGINAL: Int = 0x02
  const val CMD_PROBE_FLASH: Int = 0x03
  const val CMD_READ_RANGE: Int = 0x04
  const val CMD_ARM_WRITE: Int = 0x10
  const val CMD_DISARM_WRITE: Int = 0x11
  const val CMD_ERASE_BLOCK: Int = 0x12
  const val CMD_WRITE_BUF: Int = 0x13
  const val CMD_REBOOT_BOOTSEL: Int = 0x7F

  const val EP_VENDOR_OUT: Int = 0x01
  const val EP_VENDOR_IN: Int = 0x81

  external fun claimInterface(fd: Int, interfaceNumber: Int): Int
  external fun releaseInterface(fd: Int, interfaceNumber: Int): Int
  external fun buildPacket(cmd: Int, seq: Int, payload: ByteArray?): ByteArray?
  external fun bulkTransfer(
    fd: Int,
    endpoint: Int,
    buffer: ByteArray,
    length: Int,
    timeoutMs: Int
  ): Int

  external fun flashBootselUf2(
    fd: Int,
    interfaceNumber: Int,
    epOut: Int,
    epIn: Int,
    uf2Bytes: ByteArray
  ): Int
}
