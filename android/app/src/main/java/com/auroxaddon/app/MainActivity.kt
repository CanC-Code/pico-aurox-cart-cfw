package com.auroxaddon.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {
  private var bridgeService: IUsbBridgeService? = null
  private var lastActionMessage: String = "Idle (no-cart safe default)"
  private var twoStepConfirmed: Boolean = false
  private var verifiedBackup: BackupRecord? = null
  private var activeCartIdentified: Boolean = false
  private var activeCartHeaderCrc: Int = 0
  private var weArmedState: Boolean = false
  private var busyOperation: Boolean = false
  private val cancelRequested = AtomicBoolean(false)
  private val logLines = ArrayDeque<String>()

  private data class RomPreset(val label: String, val byteSize: Long)
  private val romPresets = listOf(
    RomPreset("4 KB (Header + Bootcode)", 4L * 1024L),
    RomPreset("4 MB (32 Mbit Cart)", 4L * 1024L * 1024L),
    RomPreset("8 MB (64 Mbit Cart)", 8L * 1024L * 1024L),
    RomPreset("16 MB (128 Mbit Cart)", 16L * 1024L * 1024L),
    RomPreset("32 MB (256 Mbit Cart)", 32L * 1024L * 1024L),
    RomPreset("64 MB (512 Mbit Cart)", 64L * 1024L * 1024L)
  )

  private val importFactoryUf2Launcher = registerForActivityResult(
    ActivityResultContracts.OpenDocument()
  ) { uri ->
    if (uri == null) {
      appendLog("Factory .uf2 import cancelled")
      return@registerForActivityResult
    }
    val res = Uf2AssetManager.importUf2FromUri(this, uri, Uf2AssetManager.FACTORY_UF2_ASSET)
    res.fold(
      onSuccess = { blocks ->
        lastActionMessage = "Imported factory_aurox.uf2 ($blocks RP2040 UF2 blocks)"
        appendLog(lastActionMessage)
      },
      onFailure = { err ->
        lastActionMessage = "Factory .uf2 rejected: ${err.message}"
        appendLog(lastActionMessage)
      }
    )
    updateUi()
  }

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
      appendLog(lastActionMessage)
      tryBindShizukuService()
      updateUi()
    }
  }

  private val binderDeadListener = Shizuku.OnBinderDeadListener {
    runOnUiThread {
      bridgeService = null
      weArmedState = false
      lastActionMessage = "Shizuku binder disconnected (/WE locked)"
      appendLog(lastActionMessage)
      updateUi()
    }
  }

  private val permissionResultListener =
    Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
      if (requestCode == 1001) {
        runOnUiThread {
          if (grantResult == PackageManager.PERMISSION_GRANTED) {
            lastActionMessage = "Shizuku permission granted; binding UsbBridgeService"
            appendLog(lastActionMessage)
            tryBindShizukuService()
          } else {
            lastActionMessage = "Shizuku permission denied (authorize in Shizuku app)"
            appendLog(lastActionMessage)
          }
          updateUi()
        }
      }
    }

  private val serviceConnection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
      bridgeService = IUsbBridgeService.Stub.asInterface(binder)
      lastActionMessage = "Shizuku UsbBridgeService connected"
      appendLog(lastActionMessage)
      updateUi()
    }

    override fun onServiceDisconnected(name: ComponentName?) {
      bridgeService = null
      weArmedState = false
      lastActionMessage = "Shizuku UsbBridgeService disconnected (/WE locked)"
      appendLog(lastActionMessage)
      updateUi()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)

    val spinner = findViewById<Spinner>(R.id.spinnerRomSize)
    spinner.adapter = ArrayAdapter(
      this,
      android.R.layout.simple_spinner_dropdown_item,
      romPresets.map { it.label }
    )

    Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
    Shizuku.addBinderDeadListener(binderDeadListener)
    Shizuku.addRequestPermissionResultListener(permissionResultListener)

    findViewById<MaterialButton>(R.id.btnCancelOp).setOnClickListener {
      cancelRequested.set(true)
      appendLog("Cancellation requested...")
    }

    findViewById<MaterialButton>(R.id.btnRefresh).setOnClickListener {
      tryBindShizukuService()
      val nodes = UsbSessionManager.findCandidateDevices(this)
      appendLog("Refreshed USB bus: ${nodes.size} node(s) visible")
      updateUi()
    }

    findViewById<MaterialButton>(R.id.btnQueryInfo).setOnClickListener {
      runAsyncUsbTask("Querying RP2040 Device (CMD_GET_INFO)") {
        runGetInfoOnce()
      }
    }

    findViewById<MaterialButton>(R.id.btnVerifyCart).setOnClickListener {
      runAsyncUsbTask("Verifying Cartridge Authenticity") {
        runVerifyCartOnce()
      }
    }

    findViewById<MaterialButton>(R.id.btnProbeFlash).setOnClickListener {
      runAsyncUsbTask("Probing CFI / JEDEC Flash Geometry") {
        runProbeFlashOnce()
      }
    }

    findViewById<MaterialButton>(R.id.btnDumpHeader).setOnClickListener {
      val preset = romPresets[spinner.selectedItemPosition.coerceIn(0, romPresets.lastIndex)]
      runAsyncUsbTask("Dumping ROM (${preset.label})") {
        runExportRegion(region = 0, byteLen = preset.byteSize, prefix = "n64_rom", ext = "z64")
      }
    }

    findViewById<MaterialButton>(R.id.btnDumpSave).setOnClickListener {
      runAsyncUsbTask("Dumping Cartridge Save (32 KB)") {
        runExportRegion(region = 1, byteLen = 32L * 1024L, prefix = "n64_save", ext = "sav")
      }
    }

    findViewById<MaterialButton>(R.id.btnFlashCustomBootsel).setOnClickListener {
      runAsyncUsbTask("Flashing custom_dumper.uf2 via BOOTSEL") {
        runBootselFlash(FirmwareTarget.CUSTOM_DUMPER)
      }
    }

    findViewById<MaterialButton>(R.id.btnImportFactoryUf2).setOnClickListener {
      importFactoryUf2Launcher.launch(arrayOf("*/*"))
    }

    findViewById<MaterialButton>(R.id.btnFlashFactoryBootsel).setOnClickListener {
      runAsyncUsbTask("Restoring factory_aurox.uf2 via BOOTSEL") {
        runBootselFlash(FirmwareTarget.FACTORY_AUROX)
      }
    }

    findViewById<MaterialButton>(R.id.btnStageBackupAndConfirm).setOnClickListener {
      val existing = verifiedBackup
      if (existing != null && existing.backupFile.isFile() && existing.byteCount >= 4096L) {
        twoStepConfirmed = true
        lastActionMessage = "Step 1 OK: using verified backup (${existing.sha256Hex.take(12)}...)"
      } else {
        val sampleSnapshot = "NO_CART_GUARD_PROBE".encodeToByteArray()
        val rec = WriteGuardManager.writeVerifiedBackup(this, "pre_write_guard", sampleSnapshot)
        if (rec != null) {
          verifiedBackup = rec
          twoStepConfirmed = true
          lastActionMessage = "Step 1 OK: guard snapshot verified (${rec.sha256Hex.take(12)}...)"
        } else {
          twoStepConfirmed = false
          lastActionMessage = "Step 1 failed: could not verify backup"
        }
      }
      appendLog(lastActionMessage)
      updateUi()
    }

    findViewById<MaterialButton>(R.id.btnArmWrite).setOnClickListener {
      if (!WriteGuardManager.canArmWrite(
          twoStepConfirmed = twoStepConfirmed,
          verifiedBackup = verifiedBackup,
          cartIdentified = activeCartIdentified,
          cartHeaderCrc = activeCartHeaderCrc
        )
      ) {
        lastActionMessage = "Arm blocked: requires >=4KB backup + 2-step confirm + identified cart CRC"
        appendLog(lastActionMessage)
        updateUi()
        return@setOnClickListener
      }
      runAsyncUsbTask("Arming /WE (CMD_ARM_WRITE)") {
        val svc = bridgeService
        val target = UsbSessionManager.findCandidateDevices(this).firstOrNull { !it.isRp2040Bootloader }
        val pfd = if (svc != null && target != null) UsbSessionManager.openDeviceFd(svc, target) else null
        if (pfd == null) {
          lastActionMessage = "Arm blocked: USB session unavailable (cart_state=NONE)"
        } else {
          pfd.use {
            val ok = UsbSessionManager.sendArmWrite(it.fd, seq = 3, cartHeaderCrc = activeCartHeaderCrc)
            weArmedState = ok
            lastActionMessage = if (ok) "Sent CMD_ARM_WRITE (/WE ARMED)" else "CMD_ARM_WRITE rejected by firmware"
          }
        }
        appendLog(lastActionMessage)
      }
    }

    findViewById<MaterialButton>(R.id.btnDisarmWrite).setOnClickListener {
      twoStepConfirmed = false
      weArmedState = false
      runAsyncUsbTask("Locking /WE (CMD_DISARM_WRITE)") {
        val svc = bridgeService
        val target = UsbSessionManager.findCandidateDevices(this).firstOrNull { !it.isRp2040Bootloader }
        val pfd = if (svc != null && target != null) UsbSessionManager.openDeviceFd(svc, target) else null
        if (pfd == null) {
          lastActionMessage = "Local confirmation cleared (/WE remains locked by default)"
        } else {
          pfd.use {
            val ok = UsbSessionManager.sendDisarmWrite(it.fd, seq = 4)
            lastActionMessage = if (ok) "Sent CMD_DISARM_WRITE (/WE locked safe)" else "CMD_DISARM_WRITE failed"
          }
        }
        appendLog(lastActionMessage)
      }
    }

    findViewById<MaterialButton>(R.id.btnRebootBootsel).setOnClickListener {
      runAsyncUsbTask("Sending CMD_REBOOT_BOOTSEL (0x7F)") {
        runRebootBootselOnce()
      }
    }

    findViewById<MaterialButton>(R.id.btnCopyLog).setOnClickListener {
      val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
      val text = buildString {
        appendLine(findViewById<TextView>(R.id.statusText).text)
        appendLine("--- LOG ---")
        logLines.forEach { appendLine(it) }
      }
      clipboard.setPrimaryClip(ClipData.newPlainText("PicoAuroxDiagnostics", text))
      Toast.makeText(this, "Diagnostics copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    appendLog("Pico Aurox Cart CFW v0.3.0 initialized (/WE locked)")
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

  private fun appendLog(msg: String) {
    val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
    if (logLines.size >= 18) {
      logLines.removeFirst()
    }
    logLines.addLast("[$ts] $msg")
  }

  private fun runAsyncUsbTask(title: String, block: suspend () -> Unit) {
    if (busyOperation) {
      Toast.makeText(this, "Another USB operation is already running", Toast.LENGTH_SHORT).show()
      return
    }
    busyOperation = true
    cancelRequested.set(false)
    showProgress(title, 0L, 0L)
    updateUi()

    lifecycleScope.launch {
      try {
        withContext(Dispatchers.IO) {
          block()
        }
      } finally {
        busyOperation = false
        hideProgress()
        updateUi()
      }
    }
  }

  private fun showProgress(title: String, done: Long, total: Long) {
    runOnUiThread {
      findViewById<MaterialCardView>(R.id.cardProgress).visibility = View.VISIBLE
      findViewById<TextView>(R.id.txtProgressTitle).text = title
      val bar = findViewById<LinearProgressIndicator>(R.id.progressBar)
      val detail = findViewById<TextView>(R.id.txtProgressDetail)
      if (total > 0L) {
        bar.isIndeterminate = false
        val permille = ((done * 1000L) / total).toInt().coerceIn(0, 1000)
        bar.progress = permille
        val pct = (done * 100L) / total
        detail.text = "$done / $total bytes ($pct%)"
      } else {
        bar.isIndeterminate = true
        detail.text = "Executing USB transaction..."
      }
    }
  }

  private fun hideProgress() {
    runOnUiThread {
      findViewById<MaterialCardView>(R.id.cardProgress).visibility = View.GONE
    }
  }

  private fun openVendorFd(): android.os.ParcelFileDescriptor? {
    val svc = bridgeService ?: run {
      lastActionMessage = "UsbBridgeService not bound"
      appendLog(lastActionMessage)
      return null
    }
    val target = UsbSessionManager.findCandidateDevices(this)
      .firstOrNull { !it.isRp2040Bootloader }
      ?: run {
        lastActionMessage = "No active N64P USB device connected"
        appendLog(lastActionMessage)
        return null
      }
    return UsbSessionManager.openDeviceFd(svc, target) ?: run {
      lastActionMessage = "Failed to open USB FD via Shizuku"
      appendLog(lastActionMessage)
      null
    }
  }

  private fun runBootselFlash(target: FirmwareTarget) {
    val svc = bridgeService ?: run {
      lastActionMessage = "UsbBridgeService not bound"
      appendLog(lastActionMessage)
      return
    }
    val bootselNode = UsbSessionManager.findCandidateDevices(this)
      .firstOrNull { it.isRp2040Bootloader }
    if (bootselNode == null) {
      val staged = UsbSessionManager.stageFirmwareAsset(this, target)
      lastActionMessage = if (staged != null) {
        "No BOOTSEL (0x2E8A:0x0003) found; ${staged.name} ready (${staged.length()} B)"
      } else {
        "No BOOTSEL device & ${target.name} not bundled/imported"
      }
      appendLog(lastActionMessage)
      return
    }
    val res = UsbSessionManager.flashBootselTarget(this, svc, bootselNode, target)
    lastActionMessage = res.fold(
      onSuccess = { blocks -> "Flashed ${target.name} ($blocks UF2 blocks) -> RP2040 rebooting" },
      onFailure = { err -> "BOOTSEL flash failed: ${err.message}" }
    )
    appendLog(lastActionMessage)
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
      appendLog(lastActionMessage)
    }
  }

  private fun runVerifyCartOnce() {
    val pfd = openVendorFd() ?: return
    pfd.use {
      val rsp = UsbSessionManager.sendVerifyOriginal(it.fd, seq = 5)
      if (rsp == null || rsp.size < 33) {
        lastActionMessage = "VERIFY_ORIGINAL failed (${rsp?.size ?: 0} B)"
        appendLog(lastActionMessage)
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
      appendLog(lastActionMessage)
    }
  }

  private fun runProbeFlashOnce() {
    val pfd = openVendorFd() ?: return
    pfd.use {
      val rsp = UsbSessionManager.sendProbeFlash(it.fd, seq = 6)
      if (rsp == null || rsp.size < 37) {
        lastActionMessage = "PROBE_FLASH failed (${rsp?.size ?: 0} B)"
        appendLog(lastActionMessage)
        return
      }
      val status = rsp[16].toInt() and 0xFF
      val cfiPresent = rsp[17].toInt() and 0xFF
      val buf = ByteBuffer.wrap(rsp).order(ByteOrder.LITTLE_ENDIAN)
      val capBytes = buf.getInt(21)
      val blkBytes = buf.getInt(25)
      lastActionMessage = "PROBE status=$status cfi=$cfiPresent cap=${capBytes}B blk=${blkBytes}B"
      appendLog(lastActionMessage)
    }
  }

  private fun runExportRegion(region: Int, byteLen: Long, prefix: String, ext: String) {
    val pfd = openVendorFd() ?: return
    pfd.use {
      val res = UsbSessionManager.dumpRegionToExports(
        context = this,
        fd = it.fd,
        region = region,
        totalBytes = byteLen,
        filePrefix = prefix,
        extension = ext,
        isCancelled = { cancelRequested.get() },
        onProgress = { done, total ->
          showProgress("Dumping $prefix ($ext)", done, total)
        }
      )
      res.fold(
        onSuccess = { export ->
          if (export.backupRecord != null) {
            verifiedBackup = export.backupRecord
          }
          lastActionMessage = "Saved ${export.locationLabel} (SHA256=${export.sha256Hex.take(12)}...)"
        },
        onFailure = { err ->
          lastActionMessage = "Dump failed: ${err.message}"
        }
      )
      appendLog(lastActionMessage)
    }
  }

  private fun runRebootBootselOnce() {
    val pfd = openVendorFd() ?: return
    pfd.use {
      val ok = UsbSessionManager.sendRebootBootsel(it.fd, seq = 2)
      weArmedState = false
      lastActionMessage = if (ok) {
        "Sent CMD_REBOOT_BOOTSEL (0x7F) -> RP2040 entering BOOTSEL"
      } else {
        "Failed to send CMD_REBOOT_BOOTSEL"
      }
      appendLog(lastActionMessage)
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
    weArmedState = (weArmed == 1)
    return "INFO status=$status fw=$fwMaj.$fwMin.$fwPat hw=$hwRev cart=$cartState weArmed=$weArmed crc=0x${Integer.toHexString(hdrCrc)}"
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
    val factorySource = if (Uf2AssetManager.isImportedOverridePresent(this, Uf2AssetManager.FACTORY_UF2_ASSET)) {
      "IMPORTED"
    } else if (hasFactoryUf2) {
      "BUNDLED"
    } else {
      "MISSING"
    }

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
    val vendorCount = usbDevices.count { !it.isRp2040Bootloader }

    val badgeShizuku = findViewById<TextView>(R.id.badgeShizuku)
    if (shizukuAlive && shizukuGranted && serviceBound) {
      badgeShizuku.text = "SHIZUKU: BOUND"
      badgeShizuku.setBackgroundResource(R.drawable.bg_pill_ok)
      badgeShizuku.setTextColor(ContextCompat.getColor(this, R.color.status_ok_fg))
    } else {
      badgeShizuku.text = "SHIZUKU: UNBOUND"
      badgeShizuku.setBackgroundResource(R.drawable.bg_pill_warn)
      badgeShizuku.setTextColor(ContextCompat.getColor(this, R.color.status_warn_fg))
    }

    val badgeWriteLock = findViewById<TextView>(R.id.badgeWriteLock)
    if (weArmedState) {
      badgeWriteLock.text = "/WE: ARMED (WRITE)"
      badgeWriteLock.setBackgroundResource(R.drawable.bg_pill_danger)
      badgeWriteLock.setTextColor(ContextCompat.getColor(this, R.color.status_danger_fg))
    } else {
      badgeWriteLock.text = "/WE: LOCKED SAFE"
      badgeWriteLock.setBackgroundResource(R.drawable.bg_pill_ok)
      badgeWriteLock.setTextColor(ContextCompat.getColor(this, R.color.status_ok_fg))
    }

    val backupSummary = verifiedBackup?.let {
      "${it.byteCount} B (${it.sha256Hex.take(10)}...)"
    } ?: "NONE"

    val statusView = findViewById<TextView>(R.id.statusText)
    statusView.text = buildString {
      appendLine("USB OTG Nodes : ${usbDevices.size} total (N64P=$vendorCount, BOOTSEL=$bootselCount)")
      appendLine("Cartridge     : identified=$activeCartIdentified | CRC32=0x${Integer.toHexString(activeCartHeaderCrc)}")
      appendLine("Custom UF2    : ready=$hasCustomUf2 (custom_dumper.uf2)")
      appendLine("Factory UF2   : $factorySource (factory_aurox.uf2)")
      appendLine("Verified Dump : $backupSummary")
      append("Last Action   : $lastActionMessage")
    }

    val eventLogView = findViewById<TextView>(R.id.txtEventLog)
    eventLogView.text = if (logLines.isEmpty()) {
      "No events recorded yet."
    } else {
      logLines.joinToString("\n")
    }
  }
}
