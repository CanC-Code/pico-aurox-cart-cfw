package com.auroxaddon.app

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import java.io.File

data class DiscoveredUsbNode(
  val deviceName: String,
  val devfsPath: String?,
  val vendorId: Int,
  val productId: Int,
  val isRp2040Bootloader: Boolean
)

enum class FirmwareTarget {
  CUSTOM_DUMPER,
  FACTORY_AUROX
}

object UsbSessionManager {
  const val VID_RASPBERRY_PI: Int = 0x2E8A
  const val PID_RPI_RP2_BOOTSEL: Int = 0x0003
  const val PID_AUROX_CFW_VENDOR: Int = 0x4A64

  fun findCandidateDevices(context: Context): List<DiscoveredUsbNode> {
    val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
      ?: return emptyList()

    return usbManager.deviceList.values.map { dev ->
      DiscoveredUsbNode(
        deviceName = dev.deviceName,
        devfsPath = resolveDevfsPath(dev),
        vendorId = dev.vendorId,
        productId = dev.productId,
        isRp2040Bootloader = (dev.vendorId == VID_RASPBERRY_PI && dev.productId == PID_RPI_RP2_BOOTSEL)
      )
    }
  }

  fun openDeviceFd(
    service: IUsbBridgeService?,
    node: DiscoveredUsbNode
  ): ParcelFileDescriptor? {
    val path = node.devfsPath ?: return null
    return try {
      service?.openUsbDevice(path)
    } catch (_: Throwable) {
      null
    }
  }

  fun sendGetInfo(fd: Int, seq: Int = 1): ByteArray? {
    val frame = NativeUsbBridge.buildPacket(
      cmd = NativeUsbBridge.CMD_GET_INFO,
      seq = seq,
      payload = null
    ) ?: return null

    val written = NativeUsbBridge.bulkTransfer(
      fd = fd,
      endpoint = NativeUsbBridge.EP_VENDOR_OUT,
      buffer = frame,
      length = frame.size,
      timeoutMs = 1000
    )
    if (written != frame.size) {
      return null
    }

    val rxBuf = ByteArray(128)
    val read = NativeUsbBridge.bulkTransfer(
      fd = fd,
      endpoint = NativeUsbBridge.EP_VENDOR_IN,
      buffer = rxBuf,
      length = rxBuf.size,
      timeoutMs = 1000
    )
    return if (read > 0) rxBuf.copyOf(read) else null
  }

  fun sendRebootBootsel(fd: Int, seq: Int = 2): Boolean {
    val frame = NativeUsbBridge.buildPacket(
      cmd = NativeUsbBridge.CMD_REBOOT_BOOTSEL,
      seq = seq,
      payload = null
    ) ?: return false

    val written = NativeUsbBridge.bulkTransfer(
      fd = fd,
      endpoint = NativeUsbBridge.EP_VENDOR_OUT,
      buffer = frame,
      length = frame.size,
      timeoutMs = 1000
    )
    return written == frame.size
  }


  fun sendArmWrite(
    fd: Int,
    seq: Int,
    cartHeaderCrc: Int,
    timeoutMs: Int = WriteGuardManager.DEFAULT_TIMEOUT_MS
  ): Boolean {
    val payload = java.nio.ByteBuffer.allocate(12)
      .order(java.nio.ByteOrder.LITTLE_ENDIAN)
      .putInt(WriteGuardManager.ARM_MAGIC)
      .putInt(cartHeaderCrc)
      .putInt(timeoutMs)
      .array()

    val frame = NativeUsbBridge.buildPacket(
      cmd = WriteGuardManager.CMD_ARM_WRITE,
      seq = seq,
      payload = payload
    ) ?: return false

    val written = NativeUsbBridge.bulkTransfer(
      fd = fd,
      endpoint = NativeUsbBridge.EP_VENDOR_OUT,
      buffer = frame,
      length = frame.size,
      timeoutMs = 1000
    )
    return written == frame.size
  }

  fun sendDisarmWrite(fd: Int, seq: Int): Boolean {
    val frame = NativeUsbBridge.buildPacket(
      cmd = WriteGuardManager.CMD_DISARM_WRITE,
      seq = seq,
      payload = null
    ) ?: return false

    val written = NativeUsbBridge.bulkTransfer(
      fd = fd,
      endpoint = NativeUsbBridge.EP_VENDOR_OUT,
      buffer = frame,
      length = frame.size,
      timeoutMs = 1000
    )
    return written == frame.size
  }

  fun stageFirmwareAsset(context: Context, target: FirmwareTarget): File? {
    val assetName = when (target) {
      FirmwareTarget.CUSTOM_DUMPER -> Uf2AssetManager.CUSTOM_UF2_ASSET
      FirmwareTarget.FACTORY_AUROX -> Uf2AssetManager.FACTORY_UF2_ASSET
    }
    return Uf2AssetManager.stageAssetToCache(context, assetName)
  }

  private fun resolveDevfsPath(device: UsbDevice): String? {
    val name = device.deviceName
    if (name.startsWith("/dev/bus/usb/")) {
      return name
    }
    val parts = name.trim('/').split('/')
    if (parts.size >= 2) {
      val bus = parts[parts.size - 2].padStart(3, '0')
      val addr = parts[parts.size - 1].padStart(3, '0')
      return "/dev/bus/usb/$bus/$addr"
    }
    return null
  }
}
