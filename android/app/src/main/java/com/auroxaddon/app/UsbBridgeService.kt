package com.auroxaddon.app

import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.Keep
import java.io.File
import kotlin.system.exitProcess

class UsbBridgeService : IUsbBridgeService.Stub() {

  @Keep
  constructor() : super()

  override fun openUsbDevice(devicePath: String): ParcelFileDescriptor? {
    if (!devicePath.startsWith("/dev/bus/usb/")) {
      Log.w(TAG, "Rejected non-USB device path: $devicePath")
      return null
    }
    val file = File(devicePath)
    if (!file.exists() || !file.canRead()) {
      Log.w(TAG, "USB node not accessible: $devicePath")
      return null
    }
    return try {
      ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to open USB device FD: $devicePath", e)
      null
    }
  }

  override fun destroy() {
    exitProcess(0)
  }

  companion object {
    private const val TAG = "UsbBridgeService"
  }
}
