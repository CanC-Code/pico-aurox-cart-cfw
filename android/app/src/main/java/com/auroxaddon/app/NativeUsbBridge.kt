package com.auroxaddon.app

object NativeUsbBridge {
  init {
    System.loadLibrary("n64p_jni")
  }

  const val CMD_GET_INFO: Int = 0x01
  const val CMD_DISARM_WRITE: Int = 0x11
  const val CMD_REBOOT_BOOTSEL: Int = 0x7F
  const val EP_VENDOR_OUT: Int = 0x01
  const val EP_VENDOR_IN: Int = 0x81

  external fun buildPacket(cmd: Int, seq: Int, payload: ByteArray?): ByteArray?
  external fun bulkTransfer(
    fd: Int,
    endpoint: Int,
    buffer: ByteArray,
    length: Int,
    timeoutMs: Int
  ): Int
}
