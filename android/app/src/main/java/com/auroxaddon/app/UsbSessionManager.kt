package com.auroxaddon.app

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
  private const val VENDOR_INTERFACE_NUM: Int = 0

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

  private fun transactVendorCommand(
    fd: Int,
    cmd: Int,
    seq: Int,
    payload: ByteArray?,
    rxCapacity: Int = 256
  ): ByteArray? {
    val frame = NativeUsbBridge.buildPacket(cmd = cmd, seq = seq, payload = payload) ?: return null
    val claimRc = NativeUsbBridge.claimInterface(fd, VENDOR_INTERFACE_NUM)
    if (claimRc < 0) {
      return null
    }
    try {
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

      val rxBuf = ByteArray(rxCapacity)
      val read = NativeUsbBridge.bulkTransfer(
        fd = fd,
        endpoint = NativeUsbBridge.EP_VENDOR_IN,
        buffer = rxBuf,
        length = rxBuf.size,
        timeoutMs = 1000
      )
      return if (read > 0) rxBuf.copyOf(read) else null
    } finally {
      NativeUsbBridge.releaseInterface(fd, VENDOR_INTERFACE_NUM)
    }
  }

  fun sendGetInfo(fd: Int, seq: Int = 1): ByteArray? {
    return transactVendorCommand(fd = fd, cmd = NativeUsbBridge.CMD_GET_INFO, seq = seq, payload = null)
  }

  fun sendVerifyOriginal(fd: Int, seq: Int = 5): ByteArray? {
    return transactVendorCommand(fd = fd, cmd = NativeUsbBridge.CMD_VERIFY_ORIGINAL, seq = seq, payload = null)
  }

  fun sendProbeFlash(fd: Int, seq: Int = 6): ByteArray? {
    return transactVendorCommand(fd = fd, cmd = NativeUsbBridge.CMD_PROBE_FLASH, seq = seq, payload = null)
  }

  fun sendReadRange(
    fd: Int,
    seq: Int = 7,
    region: Int = 0,
    offset: Int = 0,
    length: Int = 64
  ): ByteArray? {
    val payload = ByteBuffer.allocate(12)
      .order(ByteOrder.LITTLE_ENDIAN)
      .put(region.toByte())
      .put(0.toByte())
      .put(0.toByte())
      .put(0.toByte())
      .putInt(offset)
      .putInt(length)
      .array()
    return transactVendorCommand(
      fd = fd,
      cmd = NativeUsbBridge.CMD_READ_RANGE,
      seq = seq,
      payload = payload,
      rxCapacity = 256
    )
  }

  fun sendRebootBootsel(fd: Int, seq: Int = 2): Boolean {
    val rsp = transactVendorCommand(
      fd = fd,
      cmd = NativeUsbBridge.CMD_REBOOT_BOOTSEL,
      seq = seq,
      payload = null,
      rxCapacity = 64
    )
    return rsp != null && rsp.size >= 17 && (rsp[16].toInt() and 0xFF) == 0
  }

  fun sendArmWrite(
    fd: Int,
    seq: Int,
    cartHeaderCrc: Int,
    timeoutMs: Int = WriteGuardManager.DEFAULT_TIMEOUT_MS
  ): Boolean {
    val payload = ByteBuffer.allocate(12)
      .order(ByteOrder.LITTLE_ENDIAN)
      .putInt(WriteGuardManager.ARM_MAGIC)
      .putInt(cartHeaderCrc)
      .putInt(timeoutMs)
      .array()

    val rsp = transactVendorCommand(
      fd = fd,
      cmd = WriteGuardManager.CMD_ARM_WRITE,
      seq = seq,
      payload = payload,
      rxCapacity = 64
    )
    return rsp != null && rsp.size >= 17 && (rsp[16].toInt() and 0xFF) == 0
  }

  fun sendDisarmWrite(fd: Int, seq: Int): Boolean {
    val rsp = transactVendorCommand(
      fd = fd,
      cmd = WriteGuardManager.CMD_DISARM_WRITE,
      seq = seq,
      payload = null,
      rxCapacity = 64
    )
    return rsp != null && rsp.size >= 17 && (rsp[16].toInt() and 0xFF) == 0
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
