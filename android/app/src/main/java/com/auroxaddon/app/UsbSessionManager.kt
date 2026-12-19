package com.auroxaddon.app

import android.content.ContentValues
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.util.Log
import android.provider.MediaStore
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import java.io.Closeable

class UsbFdSession(
  val pfd: ParcelFileDescriptor,
  private val connection: UsbDeviceConnection? = null
) : Closeable {
  val fd: Int
    get() = pfd.fd

  override fun close() {
    try {
      pfd.close()
    } catch (_: Throwable) {
    }
    try {
      connection?.close()
    } catch (_: Throwable) {
    }
  }
}

data class DiscoveredUsbNode(
  val deviceName: String,
  val devfsPath: String?,
  val vendorId: Int,
  val productId: Int,
  val isRp2040Bootloader: Boolean,
  val mscInterfaceNumber: Int = 0,
  val mscEpOut: Int = 0x03,
  val mscEpIn: Int = 0x84
)

enum class FirmwareTarget {
  CUSTOM_DUMPER,
  FACTORY_AUROX
}

data class DumpExportResult(
  val fileName: String,
  val bytesWritten: Long,
  val sha256Hex: String,
  val locationLabel: String,
  val backupRecord: BackupRecord?
)

object UsbSessionManager {
  const val VID_RASPBERRY_PI: Int = 0x2E8A
  const val PID_RPI_RP2_BOOTSEL: Int = 0x0003
  const val PID_AUROX_CFW_VENDOR: Int = 0x4A64
  private const val VENDOR_INTERFACE_NUM: Int = 0
  private const val PREFS_NAME: String = "pico_aurox_prefs"
  private const val KEY_OUTPUT_TREE_URI: String = "output_tree_uri"
  private const val KEY_SPLIT_SUBFOLDERS: String = "split_subfolders"

  private fun crc32Ieee(data: ByteArray, offset: Int, length: Int): Int {
    var crc = 0xFFFFFFFF.toInt()
    val end = offset + length
    for (i in offset until end) {
      crc = crc xor (data[i].toInt() and 0xFF)
      for (b in 0 until 8) {
        crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xEDB88320.toInt() else (crc ushr 1)
      }
    }
    return crc xor 0xFFFFFFFF.toInt()
  }

  private fun isValidN64pFrame(rxBuf: ByteArray, read: Int, expectedCmd: Int, expectedSeq: Int): Boolean {
    if (read < 16) return false
    val magic = (rxBuf[0].toInt() and 0xFF) or
      ((rxBuf[1].toInt() and 0xFF) shl 8) or
      ((rxBuf[2].toInt() and 0xFF) shl 16) or
      ((rxBuf[3].toInt() and 0xFF) shl 24)
    val version = rxBuf[4].toInt() and 0xFF
    val rspCmd = rxBuf[5].toInt() and 0xFF
    val rspSeq = (rxBuf[6].toInt() and 0xFF) or ((rxBuf[7].toInt() and 0xFF) shl 8)
    val payloadLen = (rxBuf[8].toInt() and 0xFF) or
      ((rxBuf[9].toInt() and 0xFF) shl 8) or
      ((rxBuf[10].toInt() and 0xFF) shl 16) or
      ((rxBuf[11].toInt() and 0xFF) shl 24)
    val expectedCrc = (rxBuf[12].toInt() and 0xFF) or
      ((rxBuf[13].toInt() and 0xFF) shl 8) or
      ((rxBuf[14].toInt() and 0xFF) shl 16) or
      ((rxBuf[15].toInt() and 0xFF) shl 24)
    if (magic != 0x4E363450 || version != 1 || rspCmd != expectedCmd || rspSeq != expectedSeq) return false
    if (payloadLen < 0 || 16 + payloadLen > read) return false
    return crc32Ieee(rxBuf, 16, payloadLen) == expectedCrc
  }

  fun getCustomOutputTreeUri(context: Context): Uri? {
    val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .getString(KEY_OUTPUT_TREE_URI, null) ?: return null
    return runCatching { Uri.parse(raw) }.getOrNull()
  }

  fun setCustomOutputTreeUri(context: Context, uri: Uri?) {
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
      if (uri == null) remove(KEY_OUTPUT_TREE_URI)
      else putString(KEY_OUTPUT_TREE_URI, uri.toString())
      apply()
    }
  }

  fun isSplitSubfoldersEnabled(context: Context): Boolean {
    return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .getBoolean(KEY_SPLIT_SUBFOLDERS, true)
  }

  fun setSplitSubfoldersEnabled(context: Context, enabled: Boolean) {
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
      .putBoolean(KEY_SPLIT_SUBFOLDERS, enabled)
      .apply()
  }

  fun describeOutputDestination(context: Context): String {
    val treeUri = getCustomOutputTreeUri(context)
    val splitNote = if (isSplitSubfoldersEnabled(context)) " [ROMs/ & Saves/]" else ""
    if (treeUri != null) {
      val doc = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull()
      if (doc != null && doc.exists() && doc.canWrite()) {
        val label = doc.name ?: treeUri.lastPathSegment ?: "Custom Folder"
        return "Custom: $label$splitNote"
      }
    }
    return "Downloads/PicoAuroxCartCFW$splitNote"
  }

  fun findCandidateDevices(context: Context): List<DiscoveredUsbNode> {
    val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
      ?: return emptyList()

    return usbManager.deviceList.values.map { dev ->
      var mscIntf = 0
      var epOut = 0x03
      var epIn = 0x84
      for (i in 0 until dev.interfaceCount) {
        val intf = dev.getInterface(i)
        if (intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE) {
          mscIntf = intf.id
          for (e in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(e)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
              if (ep.direction == UsbConstants.USB_DIR_OUT) {
                epOut = ep.address
              } else {
                epIn = ep.address
              }
            }
          }
          break
        }
      }
      DiscoveredUsbNode(
        deviceName = dev.deviceName,
        devfsPath = resolveDevfsPath(dev),
        vendorId = dev.vendorId,
        productId = dev.productId,
        isRp2040Bootloader = (dev.vendorId == VID_RASPBERRY_PI && dev.productId == PID_RPI_RP2_BOOTSEL),
        mscInterfaceNumber = mscIntf,
        mscEpOut = epOut,
        mscEpIn = epIn
      )
    }
  }

  fun findUsbDevice(context: Context, node: DiscoveredUsbNode): UsbDevice? {
    val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
    return usbManager.deviceList.values.firstOrNull { dev ->
      dev.deviceName == node.deviceName ||
        (dev.vendorId == node.vendorId && dev.productId == node.productId)
    }
  }

  fun requestAndroidUsbPermission(
    context: Context,
    node: DiscoveredUsbNode,
    action: String,
    requestCode: Int = 2001
  ): Boolean {
    val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
    val dev = findUsbDevice(context, node) ?: return false
    if (usbManager.hasPermission(dev)) return true
    val intent = Intent(action).apply { setPackage(context.packageName) }
    // Android 12+ requires FLAG_MUTABLE here: UsbManager.requestPermission
    // fills in EXTRA_PERMISSION_GRANTED and EXTRA_DEVICE on delivery.
    // FLAG_IMMUTABLE strips those extras and the grant is silently lost.
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    val pi = PendingIntent.getBroadcast(context, requestCode, intent, flags)
    usbManager.requestPermission(dev, pi)
    return false
  }

  private fun openViaUsbManager(context: Context, node: DiscoveredUsbNode): UsbFdSession? {
    val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
    val dev = findUsbDevice(context, node) ?: return null
    if (!usbManager.hasPermission(dev)) return null

    val conn = usbManager.openDevice(dev) ?: return null
    // Force-claim interface 0 via system_server so Android detaches kernel usb-storage on BOOTSEL
    if (dev.interfaceCount > 0) {
      runCatching { conn.claimInterface(dev.getInterface(0), true) }
    }
    val rawFd = conn.fileDescriptor
    if (rawFd < 0) {
      conn.close()
      return null
    }
    return try {
      val dupPfd = ParcelFileDescriptor.fromFd(rawFd)
      UsbFdSession(pfd = dupPfd, connection = conn)
    } catch (_: Throwable) {
      conn.close()
      null
    }
  }

  fun openDeviceFd(
    context: Context,
    node: DiscoveredUsbNode
  ): UsbFdSession? {
    return openViaUsbManager(context, node)
  }

  fun flashBootselTarget(
    context: Context,
    node: DiscoveredUsbNode,
    target: FirmwareTarget
  ): Result<Int> {
    if (!node.isRp2040Bootloader) {
      return Result.failure(IllegalStateException("Selected USB device is not in RP2040 BOOTSEL mode"))
    }
    val staged = stageFirmwareAsset(context, target)
      ?: return Result.failure(IllegalStateException("Firmware asset not bundled or imported"))
    val uf2Bytes = staged.readBytes()
    val valid = Uf2AssetManager.validateRp2040Uf2(uf2Bytes)
    if (valid.isFailure) {
      return valid
    }
    val session = openDeviceFd(context, node)
      ?: return Result.failure(IllegalStateException("Could not open BOOTSEL USB FD via UsbManager"))
    return session.use {
      val rc = NativeUsbBridge.flashBootselUf2(
        fd = it.fd,
        interfaceNumber = node.mscInterfaceNumber,
        epOut = node.mscEpOut,
        epIn = node.mscEpIn,
        uf2Bytes = uf2Bytes
      )
      if (rc > 0) Result.success(rc) else Result.failure(IllegalStateException("BOT UF2 flash error rc=$rc"))
    }
  }

  @Synchronized
  private fun transactVendorCommand(
    fd: Int,
    cmd: Int,
    seq: Int,
    payload: ByteArray?,
    rxCapacity: Int = 256
  ): ByteArray? {
    val frame = NativeUsbBridge.buildPacket(cmd = cmd, seq = seq, payload = payload) ?: return null
    val dumpStartNs = System.nanoTime()
    var outTotalNs = 0L
    var inTotalNs = 0L
    var ioTotalNs = 0L
    var chunkCount = 0L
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
      var attempts = 0
      while (attempts < 4) {
        attempts++
        val read = NativeUsbBridge.bulkTransfer(
          fd = fd,
          endpoint = NativeUsbBridge.EP_VENDOR_IN,
          buffer = rxBuf,
          length = rxBuf.size,
          timeoutMs = 500
        )
        if (isValidN64pFrame(rxBuf, read, cmd, seq)) {
          return rxBuf.copyOf(read)
        }
        // stale/mismatched response — drain and retry
      }
      return null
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
      rxCapacity = maxOf(256, length + 32)
    )
  }

  private fun readExactN64pFrame(
    fd: Int,
    outBuf: ByteArray,
    expectedMinBytes: Int,
    timeoutMs: Int
  ): Int {
    val deadline = System.currentTimeMillis() + timeoutMs.toLong()
    var totalRead = 0
    val tmp = ByteArray(minOf(outBuf.size, 4128))
    while (totalRead < expectedMinBytes) {
      val remainingMs = (deadline - System.currentTimeMillis()).toInt()
      if (remainingMs <= 0) break
      val want = minOf(tmp.size, outBuf.size - totalRead)
      val n = NativeUsbBridge.bulkTransfer(
        fd = fd,
        endpoint = NativeUsbBridge.EP_VENDOR_IN,
        buffer = tmp,
        length = want,
        timeoutMs = remainingMs
      )
      if (n <= 0) break
      System.arraycopy(tmp, 0, outBuf, totalRead, n)
      totalRead += n
    }
    return totalRead
  }

  fun dumpRegionToExports(
    context: Context,
    fd: Int,
    region: Int,
    totalBytes: Long,
    filePrefix: String,
    extension: String,
    exactExportBaseName: String? = null,
    isCancelled: () -> Boolean,
    onProgress: (bytesDone: Long, totalBytes: Long) -> Unit
  ): Result<DumpExportResult> {
    if (totalBytes <= 0L) {
      return Result.failure(IllegalArgumentException("Invalid dump length: $totalBytes"))
    }
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val cleanBase = exactExportBaseName
      ?.replace(Regex("[\\/:*?\"<>|]"), "_")
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
    val internalFileName = if (cleanBase != null) "${cleanBase}_${stamp}.${extension}" else "${filePrefix}_${stamp}.${extension}"
    val exportFileName = if (cleanBase != null) "${cleanBase}.${extension}" else internalFileName
    val shaFileName = "${exportFileName}.sha256"

    val backupDir = File(context.filesDir, "verified_backups")
    if (!backupDir.exists()) {
      backupDir.mkdirs()
    }
    val internalFile = File(backupDir, internalFileName)
    val digest = MessageDigest.getInstance("SHA-256")
    val maxChunk = 4096
    var offset = 0L
    var seq = 100
    val rxBuf = ByteArray(maxChunk + 32)
    val payloadBuf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
    val dumpStartNs = System.nanoTime()
    var outTotalNs = 0L
    var inTotalNs = 0L
    var ioTotalNs = 0L
    var chunkCount = 0L

    val claimRc = NativeUsbBridge.claimInterface(fd, VENDOR_INTERFACE_NUM)
    if (claimRc < 0) {
      internalFile.delete()
      return Result.failure(IllegalStateException("Failed to claim USB vendor interface (rc=$claimRc)"))
    }

    try {
      internalFile.outputStream().buffered().use { out ->
        while (offset < totalBytes) {
          if (isCancelled()) {
            internalFile.delete()
            return Result.failure(IllegalStateException("Dump cancelled by user"))
          }
          val chunk = minOf(totalBytes - offset, maxChunk.toLong()).toInt()
          payloadBuf.clear()
          payloadBuf.put(region.toByte())
          payloadBuf.put(0.toByte())
          payloadBuf.put(0.toByte())
          payloadBuf.put(0.toByte())
          payloadBuf.putInt(offset.toInt())
          payloadBuf.putInt(chunk)
          val frame = NativeUsbBridge.buildPacket(
            cmd = NativeUsbBridge.CMD_READ_RANGE,
            seq = seq++,
            payload = payloadBuf.array()
          ) ?: run {
            internalFile.delete()
            return Result.failure(IllegalStateException("Failed to build CMD_READ_RANGE packet"))
          }

          val tOut0 = System.nanoTime()
          val written = NativeUsbBridge.bulkTransfer(
            fd = fd,
            endpoint = NativeUsbBridge.EP_VENDOR_OUT,
            buffer = frame,
            length = frame.size,
            timeoutMs = 1500
          )
          outTotalNs += (System.nanoTime() - tOut0)
          if (written != frame.size) {
            internalFile.delete()
            return Result.failure(IllegalStateException("USB write timeout at offset 0x${offset.toString(16)}"))
          }

          val tIn0 = System.nanoTime()
          val read = readExactN64pFrame(
            fd = fd,
            outBuf = rxBuf,
            expectedMinBytes = 17 + chunk,
            timeoutMs = 1500
          )
          inTotalNs += (System.nanoTime() - tIn0)
          if (read >= 17) {
            val status = rxBuf[16].toInt() and 0xFF
            if (status != 0) {
              internalFile.delete()
              val reason = when (status) {
                1 -> "BAD_REQ"
                2 -> "LOCKED"
                3 -> "CRC_MISM"
                4 -> "NO_CART"
                5 -> "HW_FAIL (save chip / bus no response)"
                else -> "ERR_$status"
              }
              return Result.failure(IllegalStateException("Device status=$status ($reason) at offset 0x${offset.toString(16)}"))
            }
          }
          if (read < 17 + chunk || !isValidN64pFrame(rxBuf, read, NativeUsbBridge.CMD_READ_RANGE, seq - 1)) {
            internalFile.delete()
            return Result.failure(IllegalStateException("USB read timeout/short/CRC ($read B) at offset 0x${offset.toString(16)}"))
          }
          val tIo0 = System.nanoTime()
          out.write(rxBuf, 17, chunk)
          digest.update(rxBuf, 17, chunk)
          ioTotalNs += (System.nanoTime() - tIo0)
          chunkCount++
          offset += chunk.toLong()
          if (offset % (16L * 1024L) == 0L || offset == totalBytes) {
            onProgress(offset, totalBytes)
          }
        }
      }
    } catch (t: Throwable) {
      internalFile.delete()
      return Result.failure(t)
    } finally {
      NativeUsbBridge.releaseInterface(fd, VENDOR_INTERFACE_NUM)
    }

    val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
    File(backupDir, "${internalFileName}.sha256").writeText("$shaHex  $internalFileName\n")
    val backupRec = BackupRecord(
      backupFile = internalFile,
      byteCount = totalBytes,
      sha256Hex = shaHex
    )

    val elapsedMs = maxOf(1L, (System.nanoTime() - dumpStartNs) / 1_000_000L)
    val kbPerSec = (totalBytes * 1000L) / (elapsedMs * 1024L)
    val nChunks = maxOf(1L, chunkCount)
    val outAvg = String.format(Locale.US, "%.2f", outTotalNs / 1e6 / nChunks)
    val inAvg = String.format(Locale.US, "%.2f", inTotalNs / 1e6 / nChunks)
    val ioAvg = String.format(Locale.US, "%.2f", ioTotalNs / 1e6 / nChunks)
    val statsSummary = "${elapsedMs / 1000L}.${(elapsedMs % 1000L).toString().padStart(3, '0')}s @ ${kbPerSec}KB/s | ${nChunks}c out=${outAvg}ms in=${inAvg}ms io=${ioAvg}ms"
    Log.i("PicoAuroxSpeed", "dump $exportFileName: $statsSummary")
    val baseLocation = exportFileToDestination(context, internalFile, exportFileName, shaFileName, shaHex, isRom = (region == 0))
    val locationLabel = if (region == 0 && totalBytes >= 65536L) "$baseLocation [$statsSummary]" else baseLocation
    return Result.success(
      DumpExportResult(
        fileName = exportFileName,
        bytesWritten = totalBytes,
        sha256Hex = shaHex,
        locationLabel = locationLabel,
        backupRecord = backupRec
      )
    )
  }

  private fun writeToDocumentTree(
    context: Context,
    treeUri: Uri,
    sourceFile: File,
    fileName: String,
    shaFileName: String,
    shaHex: String,
    subDirName: String?
  ): String? {
    val root = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull() ?: return null
    if (!root.exists() || !root.canWrite()) return null
    val targetDir = if (!subDirName.isNullOrBlank()) {
      root.findFile(subDirName)?.takeIf { it.isDirectory } ?: root.createDirectory(subDirName) ?: root
    } else {
      root
    }
    targetDir.findFile(fileName)?.delete()
    val outDoc = targetDir.createFile("application/octet-stream", fileName) ?: return null
    context.contentResolver.openOutputStream(outDoc.uri)?.use { out ->
      sourceFile.inputStream().use { input -> input.copyTo(out) }
    } ?: return null

    targetDir.findFile(shaFileName)?.delete()
    targetDir.createFile("text/plain", shaFileName)?.let { shaDoc ->
      context.contentResolver.openOutputStream(shaDoc.uri)?.use { out ->
        out.write("$shaHex  $fileName\n".toByteArray())
      }
    }
    val rootLabel = root.name ?: "CustomFolder"
    val subPrefix = if (targetDir != root && !subDirName.isNullOrBlank()) "$subDirName/" else ""
    return "$rootLabel/$subPrefix$fileName"
  }

  fun exportExistingFile(
    context: Context,
    sourceFile: File,
    fileName: String,
    shaFileName: String,
    shaHex: String,
    isRom: Boolean
  ): String {
    return exportFileToDestination(context, sourceFile, fileName, shaFileName, shaHex, isRom)
  }

  private fun exportFileToDestination(
    context: Context,
    sourceFile: File,
    fileName: String,
    shaFileName: String,
    shaHex: String,
    isRom: Boolean
  ): String {
    val split = isSplitSubfoldersEnabled(context)
    val subDir = if (split) (if (isRom) "ROMs" else "Saves") else null
    val treeUri = getCustomOutputTreeUri(context)
    if (treeUri != null) {
      val customLabel = runCatching {
        writeToDocumentTree(context, treeUri, sourceFile, fileName, shaFileName, shaHex, subDir)
      }.getOrNull()
      if (customLabel != null) return customLabel
    }
    return exportFileToDownloads(context, sourceFile, fileName, shaFileName, shaHex, subDir)
  }

  private fun exportFileToDownloads(
    context: Context,
    sourceFile: File,
    fileName: String,
    shaFileName: String,
    shaHex: String,
    subDirName: String? = null
  ): String {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val relPath = Environment.DIRECTORY_DOWNLOADS + "/PicoAuroxCartCFW" + (if (!subDirName.isNullOrBlank()) "/$subDirName" else "")
        runCatching {
          val delSel = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
          resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, delSel, arrayOf(fileName, "%PicoAuroxCartCFW%"))
          resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, delSel, arrayOf(shaFileName, "%PicoAuroxCartCFW%"))
        }
        val values = ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
          put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
          put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri != null) {
          resolver.openOutputStream(uri)?.use { out: OutputStream ->
            sourceFile.inputStream().use { input -> input.copyTo(out) }
          }
          val shaValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, shaFileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
          }
          resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, shaValues)?.let { shaUri ->
            resolver.openOutputStream(shaUri)?.use { out ->
              out.write("$shaHex  $fileName\n".toByteArray())
            }
          }
          "Downloads/PicoAuroxCartCFW/" + (if (!subDirName.isNullOrBlank()) "$subDirName/" else "") + fileName
        } else {
          sourceFile.absolutePath
        }
      } else {
        sourceFile.absolutePath
      }
    } catch (_: Throwable) {
      sourceFile.absolutePath
    }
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


  const val WRITE_CHUNK_MAX_BYTES: Int = 224
  const val ERASE_BLOCK_MAX_BYTES: Int = 65536

  fun sendEraseBlock(
    fd: Int,
    seq: Int,
    region: Int,
    blockOffset: Int,
    blockSize: Int
  ): Boolean {
    val payload = ByteBuffer.allocate(12)
      .order(ByteOrder.LITTLE_ENDIAN)
      .put(region.toByte())
      .put(0.toByte())
      .put(0.toByte())
      .put(0.toByte())
      .putInt(blockOffset)
      .putInt(blockSize)
      .array()
    val rsp = transactVendorCommand(
      fd = fd,
      cmd = NativeUsbBridge.CMD_ERASE_BLOCK,
      seq = seq,
      payload = payload,
      rxCapacity = 64
    )
    return rsp != null && rsp.size >= 17 && (rsp[16].toInt() and 0xFF) == 0
  }

  fun sendWriteBuf(
    fd: Int,
    seq: Int,
    region: Int,
    offset: Int,
    data: ByteArray,
    length: Int = data.size
  ): Boolean {
    if (length <= 0 || length > WRITE_CHUNK_MAX_BYTES || length > data.size) {
      return false
    }
    val payload = ByteBuffer.allocate(12 + length)
      .order(ByteOrder.LITTLE_ENDIAN)
      .put(region.toByte())
      .put(0.toByte())
      .put(0.toByte())
      .put(0.toByte())
      .putInt(offset)
      .putInt(length)
      .put(data, 0, length)
      .array()
    val rsp = transactVendorCommand(
      fd = fd,
      cmd = NativeUsbBridge.CMD_WRITE_BUF,
      seq = seq,
      payload = payload,
      rxCapacity = 64
    )
    return rsp != null && rsp.size >= 17 && (rsp[16].toInt() and 0xFF) == 0
  }

  fun flashImageWithVerification(
    fd: Int,
    region: Int,
    imageBytes: ByteArray,
    startSeq: Int,
    isCancelled: () -> Boolean,
    onProgress: (bytesDone: Long, totalBytes: Long) -> Unit
  ): Result<Long> {
    if (imageBytes.isEmpty()) {
      return Result.failure(IllegalArgumentException("Cartridge image is empty"))
    }
    var seq = startSeq
    val total = imageBytes.size.toLong()
    var erasedUntil = 0
    var offset = 0

    try {
      while (offset < imageBytes.size) {
        if (isCancelled()) {
          return Result.failure(IllegalStateException("Flash cancelled by user"))
        }
        if (offset >= erasedUntil) {
          val blkSize = minOf(ERASE_BLOCK_MAX_BYTES, imageBytes.size - erasedUntil)
          if (!sendEraseBlock(fd = fd, seq = seq++, region = region, blockOffset = erasedUntil, blockSize = blkSize)) {
            return Result.failure(IllegalStateException("CMD_ERASE_BLOCK failed at 0x${erasedUntil.toString(16)}"))
          }
          erasedUntil += blkSize
        }

        val maxRegionChunk = when (region) {
          3 -> 128 // FlashRAM requires 128-byte aligned page writes
          2 -> 224 // EEPROM 8-byte blocks (224 % 8 == 0)
          else -> WRITE_CHUNK_MAX_BYTES
        }
        val chunkLen = minOf(maxRegionChunk, imageBytes.size - offset)
        val slice = imageBytes.copyOfRange(offset, offset + chunkLen)
        if (!sendWriteBuf(fd = fd, seq = seq++, region = region, offset = offset, data = slice, length = chunkLen)) {
          return Result.failure(IllegalStateException("CMD_WRITE_BUF failed at 0x${offset.toString(16)}"))
        }

        val readRsp = sendReadRange(
          fd = fd,
          seq = seq++,
          region = region,
          offset = offset,
          length = chunkLen
        ) ?: return Result.failure(IllegalStateException("Read-back timeout at 0x${offset.toString(16)}"))

        if (readRsp.size < 17 + chunkLen || (readRsp[16].toInt() and 0xFF) != 0) {
          return Result.failure(IllegalStateException("Read-back error at 0x${offset.toString(16)}"))
        }
        for (i in 0 until chunkLen) {
          if (readRsp[17 + i] != slice[i]) {
            return Result.failure(IllegalStateException("Verify mismatch at 0x${(offset + i).toString(16)}"))
          }
        }

        offset += chunkLen
        if (offset % (16 * 1024) == 0 || offset == imageBytes.size) {
          onProgress(offset.toLong(), total)
        }
      }
      return Result.success(total)
    } finally {
      runCatching { sendDisarmWrite(fd = fd, seq = seq++) }
    }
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
