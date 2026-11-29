package com.auroxaddon.app

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.nio.ByteBuffer
import java.nio.ByteOrder
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {
  private var bridgeService: IUsbBridgeService? = null
  private var lastActionMessage: String = "Idle (no-cart safe default)"
  private var twoStepConfirmed: Boolean = false
  private var verifiedBackup: BackupRecord? = null
  private var activeCartIdentified: Boolean = false
  private var activeCartHeaderCrc: Int = 0

  private val userServiceArgs = Shizuku.UserServiceArgs(
    ComponentName(
      "com.auroxaddon.app",
      UsbBridgeService::class.java.name
    )
  )
    .daemon(false)
    .processNameSuffix("usb_bridge")
    .debuggable(BuildConfig.DEBUG)
    .version(1)

  private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
    runOnUiThread {
      lastActionMessage = "Shizuku binder received; checking permission"
      tryBindShizukuService()
      updateUi()
    }
  }

  private val binderDeadListener = Shizuku.OnBinderDeadListener {
    runOnUiThread {
      bridgeService = null
      lastActionMessage = "Shizuku binder disconnected"
      updateUi()
    }
  }

  private val permissionResultListener =
    Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
      if (requestCode == 1001) {
        runOnUiThread {
          if (grantResult == PackageManager.PERMISSION_GRANTED) {
            lastActionMessage = "Shizuku permission granted; binding UsbBridgeService"
            tryBindShizukuService()
          } else {
            lastActionMessage = "Shizuku permission denied (authorize in Shizuku app)"
          }
          updateUi()
        }
      }
    }

  private val serviceConnection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
      bridgeService = IUsbBridgeService.Stub.asInterface(binder)
      lastActionMessage = "Shizuku UsbBridgeService connected"
      updateUi()
    }

    override fun onServiceDisconnected(name: ComponentName?) {
      bridgeService = null
      lastActionMessage = "Shizuku UsbBridgeService disconnected"
      updateUi()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)

    Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
    Shizuku.addBinderDeadListener(binderDeadListener)
    Shizuku.addRequestPermissionResultListener(permissionResultListener)

    findViewById<Button>(R.id.btnRefresh).setOnClickListener {
      tryBindShizukuService()
      updateUi()
    }

    findViewById<Button>(R.id.btnQueryInfo).setOnClickListener {
      runGetInfoOnce()
      updateUi()
    }

    findViewById<Button>(R.id.btnVerifyCart).setOnClickListener {
      runVerifyCartOnce()
      updateUi()
    }

    findViewById<Button>(R.id.btnProbeFlash).setOnClickListener {
      runProbeFlashOnce()
      updateUi()
    }

    findViewById<Button>(R.id.btnDumpHeader).setOnClickListener {
      runDumpBootcode4KbOnce()
      updateUi()
    }

    findViewById<Button>(R.id.btnFlashCustomBootsel).setOnClickListener {
      runBootselFlash(FirmwareTarget.CUSTOM_DUMPER)
      updateUi()
    }

    findViewById<Button>(R.id.btnFlashFactoryBootsel).setOnClickListener {
      runBootselFlash(FirmwareTarget.FACTORY_AUROX)
      updateUi()
    }

    findViewById<Button>(R.id.btnStageBackupAndConfirm).setOnClickListener {
      val sampleSnapshot = "NO_CART_GUARD_PROBE".encodeToByteArray()
      val rec = WriteGuardManager.writeVerifiedBackup(this, "pre_write_guard", sampleSnapshot)
      if (rec != null) {
        verifiedBackup = rec
        twoStepConfirmed = true
        lastActionMessage = "Step 1 OK: backup verified (${rec.sha256Hex.take(12)}...)"
      } else {
        twoStepConfirmed = false
        lastActionMessage = "Step 1 failed: could not verify backup"
      }
      updateUi()
    }

    findViewById<Button>(R.id.btnArmWrite).setOnClickListener {
      if (!WriteGuardManager.canArmWrite(
          twoStepConfirmed = twoStepConfirmed,
          verifiedBackup = verifiedBackup,
          cartIdentified = activeCartIdentified,
          cartHeaderCrc = activeCartHeaderCrc
        )
      ) {
        lastActionMessage = "Arm blocked: requires backup + 2-step confirm + identified cart CRC"
        updateUi()
        return@setOnClickListener
      }
      val svc = bridgeService
      val target = UsbSessionManager.findCandidateDevices(this).firstOrNull { !it.isRp2040Bootloader }
      val pfd = if (svc != null && target != null) UsbSessionManager.openDeviceFd(svc, target) else null
      if (pfd == null) {
        lastActionMessage = "Arm blocked: USB session unavailable (cart_state=NONE)"
      } else {
        pfd.use {
          val ok = UsbSessionManager.sendArmWrite(it.fd, seq = 3, cartHeaderCrc = activeCartHeaderCrc)
          lastActionMessage = if (ok) "Sent CMD_ARM_WRITE" else "CMD_ARM_WRITE send failed"
        }
      }
      updateUi()
    }

    findViewById<Button>(R.id.btnDisarmWrite).setOnClickListener {
      twoStepConfirmed = false
      val svc = bridgeService
      val target = UsbSessionManager.findCandidateDevices(this).firstOrNull { !it.isRp2040Bootloader }
      val pfd = if (svc != null && target != null) UsbSessionManager.openDeviceFd(svc, target) else null
      if (pfd == null) {
        lastActionMessage = "Local confirmation cleared (/WE remains locked by default)"
      } else {
        pfd.use {
          val ok = UsbSessionManager.sendDisarmWrite(it.fd, seq = 4)
          lastActionMessage = if (ok) "Sent CMD_DISARM_WRITE (/WE locked)" else "CMD_DISARM_WRITE failed"
        }
      }
      updateUi()
    }

    findViewById<Button>(R.id.btnRebootBootsel).setOnClickListener {
      runRebootBootselOnce()
      updateUi()
    }

    updateUi()
    tryBindShizukuService()
  }

  override fun onResume() {
    super.onResume()
    tryBindShizukuService()
    updateUi()
  }

  override fun onDestroy() {
    super.onDestroy()
    Shizuku.removeBinderReceivedListener(binderReceivedListener)
    Shizuku.removeBinderDeadListener(binderDeadListener)
    Shizuku.removeRequestPermissionResultListener(permissionResultListener)
    if (bridgeService != null) {
      try {
        Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
      } catch (_: Throwable) {
      }
      bridgeService = null
    }
  }

  private fun openVendorFd(): android.os.ParcelFileDescriptor? {
    val svc = bridgeService ?: run {
      lastActionMessage = "UsbBridgeService not bound"
      return null
    }
    val target = UsbSessionManager.findCandidateDevices(this)
      .firstOrNull { !it.isRp2040Bootloader }
      ?: run {
        lastActionMessage = "No non-BOOTSEL USB device connected"
        return null
      }
    return UsbSessionManager.openDeviceFd(svc, target) ?: run {
      lastActionMessage = "Failed to open USB FD via Shizuku"
      null
    }
  }

  private fun runBootselFlash(target: FirmwareTarget) {
    val svc = bridgeService ?: run {
      lastActionMessage = "UsbBridgeService not bound"
      return
    }
    val bootselNode = UsbSessionManager.findCandidateDevices(this)
      .firstOrNull { it.isRp2040Bootloader }
    if (bootselNode == null) {
      val staged = UsbSessionManager.stageFirmwareAsset(this, target)
      lastActionMessage = if (staged != null) {
        "No BOOTSEL (0x2E8A:0x0003) found; staged ${staged.name} (${staged.length()} B)"
      } else {
        "No BOOTSEL device & asset ${target.name} not bundled"
      }
      return
    }
    val res = UsbSessionManager.flashBootselTarget(this, svc, bootselNode, target)
    lastActionMessage = res.fold(
      onSuccess = { blocks -> "Flashed ${target.name} ($blocks UF2 blocks) -> RP2040 rebooting" },
      onFailure = { err -> "BOOTSEL flash failed: ${err.message}" }
    )
  }

  private fun runGetInfoOnce() {
    val pfd = openVendorFd() ?: return
    pfd.use {
      val rsp = UsbSessionManager.sendGetInfo(it.fd, seq = 1)
      lastActionMessage = if (rsp != null && rsp.size >= 17) {
        decodeInfoSummary(rsp)
      } else {
        "GET_INFO failed or timed out (${rsp?.size ?: 0} B)"
      }
    }
  }

  private fun runVerifyCartOnce() {
    val pfd = openVendorFd() ?: return
    pfd.use {
      val rsp = UsbSessionManager.sendVerifyOriginal(it.fd, seq = 5)
      if (rsp == null || rsp.size < 33) {
        lastActionMessage = "VERIFY_ORIGINAL failed (${rsp?.size ?: 0} B)"
        return
      }
      val status = rsp[16].toInt() and 0xFF
      val cartState = rsp[17].toInt() and 0xFF
      val isOrig = rsp[18].toInt() and 0xFF
      val cfi = rsp[19].toInt() and 0xFF
      val buf = ByteBuffer.wrap(rsp).order(ByteOrder.LITTLE_ENDIAN)
      val hdrCrc = buf.getInt(25)
      activeCartIdentified = (status == 0 && cartState == 2)
      activeCartHeaderCrc = hdrCrc
      lastActionMessage = "VERIFY status=$status cart=$cartState orig=$isOrig cfi=$cfi crc=0x${Integer.toHexString(hdrCrc)}"
    }
  }

  private fun runProbeFlashOnce() {
    val pfd = openVendorFd() ?: return
    pfd.use {
      val rsp = UsbSessionManager.sendProbeFlash(it.fd, seq = 6)
      if (rsp == null || rsp.size < 37) {
        lastActionMessage = "PROBE_FLASH failed (${rsp?.size ?: 0} B)"
        return
      }
      val status = rsp[16].toInt() and 0xFF
      val cfiPresent = rsp[17].toInt() and 0xFF
      val buf = ByteBuffer.wrap(rsp).order(ByteOrder.LITTLE_ENDIAN)
      val capBytes = buf.getInt(21)
      val blkBytes = buf.getInt(25)
      lastActionMessage = "PROBE status=$status cfi=$cfiPresent cap=${capBytes}B blk=${blkBytes}B"
    }
  }

  private fun runDumpBootcode4KbOnce() {
    val pfd = openVendorFd() ?: return
    pfd.use {
      val dumpBytes = UsbSessionManager.readContiguousRange(
        fd = it.fd,
        region = 0,
        startOffset = 0,
        totalBytes = 4096,
        startSeq = 20
      )
      if (dumpBytes == null || dumpBytes.size != 4096) {
        lastActionMessage = "4KB header+bootcode read failed (no cart or timeout)"
        return
      }
      val rec = WriteGuardManager.writeVerifiedBackup(this, "cart_boot4kb", dumpBytes)
      if (rec != null) {
        verifiedBackup = rec
        lastActionMessage = "Backed up 4KB boot block (${rec.sha256Hex.take(12)}...)"
      } else {
        lastActionMessage = "4KB backup SHA-256 verification failed"
      }
    }
  }

  private fun runRebootBootselOnce() {
    val pfd = openVendorFd() ?: return
    pfd.use {
      val ok = UsbSessionManager.sendRebootBootsel(it.fd, seq = 2)
      lastActionMessage = if (ok) {
        "Sent CMD_REBOOT_BOOTSEL (0x7F)"
      } else {
        "Failed to send CMD_REBOOT_BOOTSEL"
      }
    }
  }

  private fun decodeInfoSummary(raw: ByteArray): String {
    val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
    if (raw.size < 33) {
      return "GET_INFO raw ${raw.size} B"
    }
    val status = raw[16].toInt() and 0xFF
    val fwMaj = raw[17].toInt() and 0xFF
    val fwMin = raw[18].toInt() and 0xFF
    val fwPat = raw[19].toInt() and 0xFF
    val hwRev = raw[20].toInt() and 0xFF
    val cartState = raw[21].toInt() and 0xFF
    val weArmed = raw[22].toInt() and 0xFF
    val hdrCrc = buf.getInt(29)
    activeCartIdentified = (cartState == 2)
    activeCartHeaderCrc = hdrCrc
    return "status=$status fw=$fwMaj.$fwMin.$fwPat hw=$hwRev cart=$cartState weArmed=$weArmed crc=0x${Integer.toHexString(hdrCrc)}"
  }

  private fun tryBindShizukuService() {
    try {
      if (!Shizuku.pingBinder()) {
        lastActionMessage = "Shizuku binder not reachable (start Shizuku app first)"
        return
      }
      if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
        if (bridgeService == null) {
          Shizuku.bindUserService(userServiceArgs, serviceConnection)
          lastActionMessage = "Binding Shizuku UsbBridgeService..."
        }
      } else {
        lastActionMessage = "Requesting Shizuku permission..."
        Shizuku.requestPermission(1001)
      }
    } catch (t: Throwable) {
      lastActionMessage = "Shizuku error: ${t.javaClass.simpleName}: ${t.message}"
    }
  }

  private fun updateUi() {
    val hasCustomUf2 = Uf2AssetManager.hasAsset(this, Uf2AssetManager.CUSTOM_UF2_ASSET)
    val hasFactoryUf2 = Uf2AssetManager.hasAsset(this, Uf2AssetManager.FACTORY_UF2_ASSET)
    val probePacket = NativeUsbBridge.buildPacket(
      cmd = NativeUsbBridge.CMD_GET_INFO,
      seq = 1,
      payload = null
    )
    val packetBytes = probePacket?.size ?: 0
    val shizukuAlive = try {
      Shizuku.pingBinder()
    } catch (_: Throwable) {
      false
    }
    val shizukuGranted = if (shizukuAlive) {
      try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
      } catch (_: Throwable) {
        false
      }
    } else {
      false
    }
    val serviceBound = bridgeService != null
    val usbDevices = UsbSessionManager.findCandidateDevices(this)
    val bootselCount = usbDevices.count { it.isRp2040Bootloader }

    val statusView = findViewById<TextView>(R.id.statusText)
    statusView.text = buildString {
      appendLine("Pico Aurox Cart CFW (v2.2)")
      appendLine("Write lock (/WE GPIO 18): LOCKED BY DEFAULT")
      appendLine("No-cart safe mode: READY")
      appendLine("Bundled custom_dumper.uf2 asset: $hasCustomUf2")
      appendLine("Bundled factory_aurox.uf2 asset: $hasFactoryUf2")
      appendLine("N64P GET_INFO frame bytes: $packetBytes")
      appendLine("Shizuku binder reachable: $shizukuAlive (granted=$shizukuGranted)")
      appendLine("UsbBridgeService bound: $serviceBound")
      appendLine("Connected USB nodes: ${usbDevices.size} (BOOTSEL=$bootselCount)")
      append("Last action: $lastActionMessage")
    }
  }
}
