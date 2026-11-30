package com.auroxaddon.app

object NativeUsbBridge {
  init {
    System.loadLibrary("n64p_jni")
  }

  external fun claimInterface(fd: Int, iface: Int): Int
  external fun releaseInterface(fd: Int, iface: Int): Int
  external fun buildPacket(cmd: Int, seq: Int, payload: ByteArray?): ByteArray?
  external fun bulkTransfer(fd: Int, endpoint: Int, data: ByteArray?, timeoutMs: Int): Int
  external fun flashBootselUf2(fd: Int, iface: Int, uf2Bytes: ByteArray): Int
}
