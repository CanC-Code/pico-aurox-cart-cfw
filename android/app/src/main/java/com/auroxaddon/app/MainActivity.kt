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

    findViewById<Button>(R.id.btnRefresh).setOnClickListener {
      tryBindShizukuService()
      lastActionMessage = "Refreshed USB & Shizuku state"
      updateUi()
    }

    findViewById<Button>(R.id.btnQueryInfo).setOnClickListener {
      runGetInfoOnce()
      updateUi()
    }

    findViewById<Button>(R.id.btnStageCustomUf2).setOnClickListener {
      val staged = UsbSessionManager.stageFirmwareAsset(this, FirmwareTarget.CUSTOM_DUMPER)
      lastActionMessage = if (staged != null) {
        "Staged ${staged.name} (${staged.length()} B)"
      } else {
        "Asset custom_dumper.uf2 not present yet"
      }
      updateUi()
    }

    findViewById<Button>(R.id.btnStageFactoryUf2).setOnClickListener {
      val staged = UsbSessionManager.stageFirmwareAsset(this, FirmwareTarget.FACTORY_AUROX)
      lastActionMessage = if (staged != null) {
        "Staged ${staged.name} (${staged.length()} B)"
      } else {
        "Asset factory_aurox.uf2 not present yet"
      }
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
    updateUi()
  }

  override fun onDestroy() {
    super.onDestroy()
    if (bridgeService != null) {
      try {
        Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
      } catch (_: Throwable) {
      }
      bridgeService = null
    }
  }

  private fun runGetInfoOnce() {
    val svc = bridgeService ?: run {
      lastActionMessage = "UsbBridgeService not bound"
      return
    }
    val target = UsbSessionManager.findCandidateDevices(this)
      .firstOrNull { !it.isRp2040Bootloader }
      ?: run {
        lastActionMessage = "No non-BOOTSEL USB device connected"
        return
      }
    val pfd = UsbSessionManager.openDeviceFd(svc, target) ?: run {
      lastActionMessage = "Failed to open USB FD via Shizuku"
      return
    }
    pfd.use {
      val rsp = UsbSessionManager.sendGetInfo(it.fd, seq = 1)
      lastActionMessage = if (rsp != null && rsp.size >= 13) {
        decodeInfoSummary(rsp)
      } else {
        "GET_INFO timed out or returned short frame (${rsp?.size ?: 0} B)"
      }
    }
  }

  private fun runRebootBootselOnce() {
    val svc = bridgeService ?: run {
      lastActionMessage = "UsbBridgeService not bound"
      return
    }
    val target = UsbSessionManager.findCandidateDevices(this)
      .firstOrNull { !it.isRp2040Bootloader }
      ?: run {
        lastActionMessage = "No non-BOOTSEL USB device connected"
        return
      }
    val pfd = UsbSessionManager.openDeviceFd(svc, target) ?: run {
      lastActionMessage = "Failed to open USB FD via Shizuku"
      return
    }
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
    // Header is 12 bytes + 1 status byte + n64p_info_rsp_s (16 bytes) = 29 bytes
    if (raw.size < 29) {
      return "GET_INFO raw ${raw.size} B"
    }
    val status = raw[12].toInt() and 0xFF
    val fwMaj = raw[13].toInt() and 0xFF
    val fwMin = raw[14].toInt() and 0xFF
    val fwPat = raw[15].toInt() and 0xFF
    val hwRev = raw[16].toInt() and 0xFF
    val cartState = raw[17].toInt() and 0xFF
    val weArmed = raw[18].toInt() and 0xFF
    val hdrCrc = buf.getInt(25)
    activeCartIdentified = (cartState == 2)
    activeCartHeaderCrc = hdrCrc
    return "status=$status fw=$fwMaj.$fwMin.$fwPat hw=$hwRev cart=$cartState weArmed=$weArmed crc=0x${Integer.toHexString(hdrCrc)}"
  }

  private fun tryBindShizukuService() {
    try {
      if (!Shizuku.pingBinder()) {
        return
      }
      if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
        Shizuku.bindUserService(userServiceArgs, serviceConnection)
      } else {
        Shizuku.requestPermission(1001)
      }
    } catch (_: Throwable) {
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
    val serviceBound = bridgeService != null
    val usbDevices = UsbSessionManager.findCandidateDevices(this)

    val statusView = findViewById<TextView>(R.id.statusText)
    statusView.text = buildString {
      appendLine("Pico Aurox Cart CFW (v2.1)")
      appendLine("Write lock (/WE GPIO 18): LOCKED BY DEFAULT")
      appendLine("No-cart safe mode: READY")
      appendLine("Bundled custom_dumper.uf2 asset: $hasCustomUf2")
      appendLine("Bundled factory_aurox.uf2 asset: $hasFactoryUf2")
      appendLine("N64P GET_INFO frame bytes: $packetBytes")
      appendLine("Shizuku binder reachable: $shizukuAlive")
      appendLine("UsbBridgeService bound: $serviceBound")
      appendLine("Connected USB nodes: ${usbDevices.size}")
      append("Last action: $lastActionMessage")
    }
  }
}
