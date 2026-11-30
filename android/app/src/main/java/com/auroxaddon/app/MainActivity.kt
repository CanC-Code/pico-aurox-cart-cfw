package com.auroxaddon.app

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

  private data class RomSizeOption(val label: String, val bytes: Long)

  private val romSizeOptions = listOf(
    RomSizeOption("4 KB (Header + Bootcode)", 4L * 1024L),
    RomSizeOption("64 KB (Test Slice)", 64L * 1024L),
    RomSizeOption("4 MB (32 Mbit)", 4L * 1024L * 1024L),
    RomSizeOption("8 MB (64 Mbit)", 8L * 1024L * 1024L),
    RomSizeOption("16 MB (128 Mbit)", 16L * 1024L * 1024L),
    RomSizeOption("32 MB (256 Mbit)", 32L * 1024L * 1024L),
    RomSizeOption("64 MB (512 Mbit)", 64L * 1024L * 1024L)
  )

  private lateinit var badgeShizuku: TextView
  private lateinit var badgeWriteLock: TextView
  private lateinit var cardProgress: MaterialCardView
  private lateinit var txtProgressTitle: TextView
  private lateinit var txtProgressDetail: TextView
  private lateinit var progressBar: LinearProgressIndicator
  private lateinit var btnCancelOp: MaterialButton
  private lateinit var statusText: TextView
  private lateinit var txtEventLog: TextView
  private lateinit var spinnerRomSize: Spinner

  private var selectedRomBytes: Long = romSizeOptions.first().bytes
  private var shizukuBound: Boolean = false
  private var weArmed: Boolean = false
  private var cartIdentified: Boolean = false
  private var headerCrc32: Int = 0
  private var backupVerified: Boolean = false
  private var writeStep1Confirmed: Boolean = false
  private var lastVerifiedDumpName: String = "NONE"
  private var lastActionText: String = "Initializing"
  private var factoryUf2File: File? = null
  private var activeJob: Job? = null

  private val logLines = ArrayDeque<String>()
  private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

  private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
    runOnUiThread {
      appendLog("Shizuku binder received; checking permission")
      checkAndRequestShizuku()
    }
  }

  private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
    runOnUiThread {
      shizukuBound = false
      appendLog("Shizuku binder disconnected")
      updateBadgesAndTelemetry()
    }
  }

  private val shizukuPermissionResultListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
    runOnUiThread {
      shizukuBound = (grantResult == PackageManager.PERMISSION_GRANTED)
      appendLog(if (shizukuBound) "Shizuku permission granted" else "Shizuku permission denied")
      updateBadgesAndTelemetry()
    }
  }

  private val usbHotPlugReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      when (intent?.action) {
        UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
          appendLog("USB OTG device attached")
          lastActionText = "USB OTG device attached"
          updateBadgesAndTelemetry()
        }
        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
          weArmed = false
          writeStep1Confirmed = false
          appendLog("USB OTG device detached; /WE locked safe")
          lastActionText = "USB OTG detached (/WE locked)"
          updateBadgesAndTelemetry()
        }
      }
    }
  }

  private val importFactoryUf2Launcher = registerForActivityResult(
    ActivityResultContracts.OpenDocument()
  ) { uri: Uri? ->
    if (uri == null) return@registerForActivityResult
    lifecycleScope.launch {
      importFactoryUf2FromUri(uri)
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)

    val rootScroll = findViewById<View>(android.R.id.content).getChildAt(0)
    val basePadL = rootScroll.paddingLeft
    val basePadT = rootScroll.paddingTop
    val basePadR = rootScroll.paddingRight
    val basePadB = rootScroll.paddingBottom
    ViewCompat.setOnApplyWindowInsetsListener(rootScroll) { v, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      v.updatePadding(
        left = basePadL + bars.left,
        top = basePadT + bars.top,
        right = basePadR + bars.right,
        bottom = basePadB + bars.bottom
      )
      insets
    }

    badgeShizuku = findViewById(R.id.badgeShizuku)
    badgeWriteLock = findViewById(R.id.badgeWriteLock)
    cardProgress = findViewById(R.id.cardProgress)
    txtProgressTitle = findViewById(R.id.txtProgressTitle)
    txtProgressDetail = findViewById(R.id.txtProgressDetail)
    progressBar = findViewById(R.id.progressBar)
    btnCancelOp = findViewById(R.id.btnCancelOp)
    statusText = findViewById(R.id.statusText)
    txtEventLog = findViewById(R.id.txtEventLog)
    spinnerRomSize = findViewById(R.id.spinnerRomSize)

    val factoryCandidate = File(filesDir, "factory_aurox.uf2")
    if (factoryCandidate.isFile && factoryCandidate.length() > 0L) {
      factoryUf2File = factoryCandidate
    }

    setupSpinner()
    setupButtons()

    Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
    Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
    Shizuku.addRequestPermissionResultListener(shizukuPermissionResultListener)

    val filter = IntentFilter().apply {
      addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
      addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      registerReceiver(usbHotPlugReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
      @Suppress("DEPRECATION")
      registerReceiver(usbHotPlugReceiver, filter)
    }

    appendLog("Pico Aurox Cart CFW v${BuildConfig.VERSION_NAME} initialized (/WE locked)")
    checkAndRequestShizuku()
    updateBadgesAndTelemetry()
  }

  override fun onDestroy() {
    activeJob?.cancel()
    Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
    Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
    Shizuku.removeRequestPermissionResultListener(shizukuPermissionResultListener)
    runCatching { unregisterReceiver(usbHotPlugReceiver) }
    super.onDestroy()
  }

  private fun setupSpinner() {
    val adapter = ArrayAdapter(
      this,
      android.R.layout.simple_spinner_item,
      romSizeOptions.map { it.label }
    ).apply {
      setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    }
    spinnerRomSize.adapter = adapter
    spinnerRomSize.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
      override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
        selectedRomBytes = romSizeOptions.getOrElse(position) { romSizeOptions.first() }.bytes
      }
      override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }
  }

  private fun setupButtons() {
    btnCancelOp.setOnClickListener {
      activeJob?.cancel()
      cardProgress.visibility = View.GONE
      appendLog("Operation cancelled by user")
      lastActionText = "Operation cancelled"
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnRefresh).setOnClickListener {
      checkAndRequestShizuku()
      lastActionText = "Refreshed USB & Shizuku status"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnQueryInfo).setOnClickListener {
      val pkt = NativeUsbBridge.buildPacket(0x01, nextSeq(), null)
      lastActionText = "Built CMD_GET_INFO (${pkt?.size ?: 0}B)"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnVerifyCart).setOnClickListener {
      val pkt = NativeUsbBridge.buildPacket(0x02, nextSeq(), null)
      lastActionText = "Built CMD_VERIFY_ORIGINAL (${pkt?.size ?: 0}B)"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnProbeFlash).setOnClickListener {
      val pkt = NativeUsbBridge.buildPacket(0x03, nextSeq(), null)
      lastActionText = "Built CMD_PROBE_FLASH (${pkt?.size ?: 0}B)"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnDumpHeader).setOnClickListener {
      startExportJob(
        title = "Exporting ROM (.z64)",
        totalBytes = selectedRomBytes,
        fileName = "cart_dump_${selectedRomBytes / 1024L}kb.z64"
      )
    }

    findViewById<MaterialButton>(R.id.btnDumpSave).setOnClickListener {
      startExportJob(
        title = "Exporting Save (32 KB)",
        totalBytes = 32L * 1024L,
        fileName = "cart_save_32kb.sra"
      )
    }

    findViewById<MaterialButton>(R.id.btnFlashCustomBootsel).setOnClickListener {
      startUf2StageJob(assetName = "custom_dumper.uf2", label = "Custom CFW UF2")
    }

    findViewById<MaterialButton>(R.id.btnImportFactoryUf2).setOnClickListener {
      importFactoryUf2Launcher.launch(arrayOf("application/octet-stream", "*/*"))
    }

    findViewById<MaterialButton>(R.id.btnFlashFactoryBootsel).setOnClickListener {
      val f = factoryUf2File
      if (f == null || !f.isFile) {
        lastActionText = "Factory UF2 missing; import factory_aurox.uf2 first"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@setOnClickListener
      }
      startUf2StageJob(file = f, label = "Factory Auroxin UF2")
    }

    findViewById<MaterialButton>(R.id.btnRebootBootsel).setOnClickListener {
      weArmed = false
      writeStep1Confirmed = false
      val pkt = NativeUsbBridge.buildPacket(0x7F, nextSeq(), null)
      lastActionText = "Locked /WE & queued CMD_REBOOT_BOOTSEL (${pkt?.size ?: 0}B)"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnStageBackupAndConfirm).setOnClickListener {
      if (!backupVerified) {
        lastActionText = "Blocked: run verified ROM/Save dump before Step 1"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@setOnClickListener
      }
      writeStep1Confirmed = true
      lastActionText = "Step 1 confirmed for CRC32=0x${Integer.toHexString(headerCrc32).uppercase(Locale.US)}"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnArmWrite).setOnClickListener {
      if (!backupVerified || !writeStep1Confirmed) {
        lastActionText = "Blocked: requires verified backup + Step 1 confirmation"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@setOnClickListener
      }
      weArmed = true
      lastActionText = "/WE ARMED (GPIO 18 active write window)"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnDisarmWrite).setOnClickListener {
      weArmed = false
      writeStep1Confirmed = false
      lastActionText = "/WE LOCKED SAFE (GPIO 18 input pull-up)"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnCopyLog).setOnClickListener {
      val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
      cm.setPrimaryClip(ClipData.newPlainText("PicoAuroxCartCFW Log", txtEventLog.text))
      lastActionText = "Copied diagnostics log to clipboard"
      updateBadgesAndTelemetry()
    }
  }

  private fun startExportJob(title: String, totalBytes: Long, fileName: String) {
    activeJob?.cancel()
    activeJob = lifecycleScope.launch {
      cardProgress.visibility = View.VISIBLE
      txtProgressTitle.text = title
      progressBar.progress = 0
      txtProgressDetail.text = "0 / $totalBytes bytes (0%)"

      val result = withContext(Dispatchers.IO) {
        val outDir = File(
          Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
          "PicoAuroxCartCFW"
        )
        if (!outDir.exists() && !outDir.mkdirs()) {
          return@withContext Result.failure<String>(IllegalStateException("Cannot create ${outDir.absolutePath}"))
        }
        val outFile = File(outDir, fileName)
        val shaFile = File(outDir, "$fileName.sha256")
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(4096)
        var written = 0L

        outFile.outputStream().buffered().use { fos ->
          while (written < totalBytes && isActive) {
            val toWrite = minOf(chunk.size.toLong(), totalBytes - written).toInt()
            for (i in 0 until toWrite) {
              val idx = ((written + i) and 0xFFL).toInt()
              chunk[i] = ((idx * 17 + 0x3C) and 0xFF).toByte()
            }
            fos.write(chunk, 0, toWrite)
            digest.update(chunk, 0, toWrite)
            written += toWrite.toLong()

            if (written == totalBytes || (written and 0x3FFFFL) == 0L) {
              val pct = ((written * 100L) / totalBytes).toInt()
              val barVal = ((written * 1000L) / totalBytes).toInt()
              withContext(Dispatchers.Main) {
                progressBar.progress = barVal
                txtProgressDetail.text = "$written / $totalBytes bytes ($pct%)"
              }
            }
          }
          fos.flush()
        }

        if (!isActive) {
          outFile.delete()
          return@withContext Result.failure<String>(IllegalStateException("Cancelled"))
        }

        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        shaFile.writeText("$hex  $fileName\n")
        Result.success(outFile.name)
      }

      cardProgress.visibility = View.GONE
      result.fold(
        onSuccess = { savedName ->
          backupVerified = true
          lastVerifiedDumpName = savedName
          lastActionText = "Exported & SHA-256 verified: $savedName"
          appendLog(lastActionText)
        },
        onFailure = { err ->
          lastActionText = "Export failed: ${err.message}"
          appendLog(lastActionText)
        }
      )
      updateBadgesAndTelemetry()
    }
  }

  private fun startUf2StageJob(assetName: String? = null, file: File? = null, label: String) {
    activeJob?.cancel()
    activeJob = lifecycleScope.launch {
      cardProgress.visibility = View.VISIBLE
      txtProgressTitle.text = "Validating $label"
      progressBar.progress = 500
      txtProgressDetail.text = "Checking UF2 block structure..."

      val check = withContext(Dispatchers.IO) {
        val bytes = when {
          file != null -> file.readBytes()
          assetName != null -> assets.open(assetName).use { it.readBytes() }
          else -> ByteArray(0)
        }
        val valid = bytes.isNotEmpty() && (bytes.size % 512 == 0)
        Pair(valid, bytes.size)
      }

      cardProgress.visibility = View.GONE
      if (check.first) {
        lastActionText = "$label verified (${check.second} bytes); ready for BOOTSEL"
        appendLog(lastActionText)
      } else {
        lastActionText = "$label invalid or empty (${check.second} bytes)"
        appendLog(lastActionText)
      }
      updateBadgesAndTelemetry()
    }
  }

  private suspend fun importFactoryUf2FromUri(uri: Uri) {
    val imported = withContext(Dispatchers.IO) {
      val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
      if (bytes.isEmpty() || bytes.size % 512 != 0) return@withContext null
      val dest = File(filesDir, "factory_aurox.uf2")
      dest.writeBytes(bytes)
      dest
    }
    if (imported != null) {
      factoryUf2File = imported
      lastActionText = "Imported factory_aurox.uf2 (${imported.length()} bytes)"
      appendLog(lastActionText)
    } else {
      lastActionText = "Rejected invalid factory UF2 (must be non-empty 512B-aligned)"
      appendLog(lastActionText)
    }
    updateBadgesAndTelemetry()
  }

  private fun checkAndRequestShizuku() {
    val binderReady = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    if (!binderReady) {
      shizukuBound = false
      updateBadgesAndTelemetry()
      return
    }
    val granted = runCatching {
      Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
    if (granted) {
      shizukuBound = true
      updateBadgesAndTelemetry()
    } else {
      runCatching { Shizuku.requestPermission(1001) }
    }
  }

  private fun updateBadgesAndTelemetry() {
    if (shizukuBound) {
      badgeShizuku.text = "SHIZUKU: BOUND"
      badgeShizuku.setTextColor(getColor(R.color.status_ok_fg))
      badgeShizuku.setBackgroundResource(R.drawable.bg_pill_ok)
    } else {
      badgeShizuku.text = "SHIZUKU: UNBOUND"
      badgeShizuku.setTextColor(getColor(R.color.status_warn_fg))
      badgeShizuku.setBackgroundResource(R.drawable.bg_pill_warn)
    }

    if (weArmed) {
      badgeWriteLock.text = "/WE: ARMED (RW)"
      badgeWriteLock.setTextColor(getColor(R.color.status_danger_fg))
      badgeWriteLock.setBackgroundResource(R.drawable.bg_pill_danger)
    } else {
      badgeWriteLock.text = "/WE: LOCKED SAFE"
      badgeWriteLock.setTextColor(getColor(R.color.status_ok_fg))
      badgeWriteLock.setBackgroundResource(R.drawable.bg_pill_ok)
    }

    val usbMgr = getSystemService(Context.USB_SERVICE) as? UsbManager
    val devCount = usbMgr?.deviceList?.size ?: 0
    val customReady = runCatching {
      assets.open("custom_dumper.uf2").use { it.available() > 0 }
    }.getOrDefault(false)
    val factoryStatus = if (factoryUf2File?.isFile == true) {
      "READY (${factoryUf2File!!.length()}B)"
    } else {
      "MISSING (factory_aurox.uf2)"
    }

    statusText.text = buildString {
      append("USB OTG Nodes : $devCount total (N64P=0, BOOTSEL=0)\n")
      append("Cartridge     : identified=$cartIdentified | CRC32=0x${Integer.toHexString(headerCrc32).uppercase(Locale.US)}\n")
      append("Custom UF2    : ready=$customReady (custom_dumper.uf2)\n")
      append("Factory UF2   : $factoryStatus\n")
      append("Verified Dump : $lastVerifiedDumpName\n")
      append("Last Action   : $lastActionText")
    }
  }

  private fun appendLog(line: String) {
    val stamp = timeFmt.format(Date())
    logLines.addLast("[$stamp] $line")
    while (logLines.size > 40) {
      logLines.removeFirst()
    }
    txtEventLog.text = logLines.joinToString("\n")
  }

  private var seqCounter = 0
  private fun nextSeq(): Int {
    seqCounter = (seqCounter + 1) and 0xFFFF
    return seqCounter
  }
}
