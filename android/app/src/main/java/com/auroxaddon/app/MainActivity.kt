package com.auroxaddon.app

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.ImageView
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
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

  private data class RomSizeOption(val label: String, val bytes: Long)

  private val romSizeOptions = listOf(
    RomSizeOption("4 KB (Header + Bootcode)", 4L * 1024L),
    RomSizeOption("64 KB (Test Slice)", 64L * 1024L),
    RomSizeOption("4 MB (32 Mbit)", 4L * 1024L * 1024L),
    RomSizeOption("8 MB (64 Mbit)", 8L * 1024L * 1024L),
    RomSizeOption("12 MB (96 Mbit)", 12L * 1024L * 1024L),
    RomSizeOption("16 MB (128 Mbit)", 16L * 1024L * 1024L),
    RomSizeOption("32 MB (256 Mbit)", 32L * 1024L * 1024L),
    RomSizeOption("64 MB (512 Mbit)", 64L * 1024L * 1024L)
  )

  private lateinit var badgeUsbStatus: TextView
  private lateinit var badgeWriteLock: TextView
  private lateinit var cardProgress: MaterialCardView
  private lateinit var panelFirmwareSettings: MaterialCardView
  private lateinit var panelUsageGuide: MaterialCardView
  private lateinit var imgCartHero: ImageView
  private lateinit var txtCartHeroTitle: TextView
  private lateinit var txtCartHeroSubtitle: TextView
  private lateinit var badgeCartSlot: TextView
  private lateinit var badgeCartType: TextView
  private lateinit var txtCartDetailsBody: TextView
  private lateinit var txtNextStepHint: TextView
  private lateinit var txtProgressTitle: TextView
  private lateinit var txtProgressDetail: TextView
  private lateinit var progressBar: LinearProgressIndicator
  private lateinit var btnCancelOp: MaterialButton
  private lateinit var statusText: TextView
  private lateinit var txtTileUsb: TextView
  private lateinit var txtTileCart: TextView
  private lateinit var txtTileFirmware: TextView
  private lateinit var txtTileBackup: TextView
  private lateinit var txtLastAction: TextView
  private lateinit var txtOutputFolder: TextView
  private lateinit var txtEventLog: TextView
  private lateinit var spinnerRomSize: Spinner
  private var selectedRomBytes: Long = romSizeOptions.first().bytes
  private var hwDetectedRomBytes: Long = 0L
  private var weArmed: Boolean = false
  private var cartIdentified: Boolean = false
  private var headerCrc32: Int = 0
  private var twoStepConfirmed: Boolean = false
  private var verifiedBackup: BackupRecord? = null
  private var lastVerifiedDumpName: String = "NONE"
  private var cartMediaCategory: String = "UNAUDITED"
  private var cartGameTitle: String = ""
  private var cartCodeAndRegion: String = ""
  private var cartCicLabel: String = ""
  private var cartHeaderChecksums: String = ""
  private var cartFlashChipSummary: String = ""
  private data class SaveSpec(
    val region: Int,
    val bytes: Long,
    val ext: String,
    val label: String
  )

  private data class CartProfile(
    val romBytes: Long,
    val saveSpec: SaveSpec
  )

  private var detectedSaveSpec: SaveSpec = SaveSpec(region = 1, bytes = 32L * 1024L, ext = "sra", label = "SRAM 32KB")
  private var cartOnChipSaveStatus: String = "Not Scanned"
  private var cartSaveHistoryLines: List<String> = emptyList()
  private var selectedRomBytesData: ByteArray? = null
  private var selectedRomLabel: String = "NONE"
  private lateinit var txtSelectedRom: TextView
  private var selectedSaveBytesData: ByteArray? = null
  private var selectedSaveLabel: String = "NONE"
  private lateinit var txtSelectedSave: TextView
  private var toolsSelectedIsSave: Boolean = false
  private var backupFilterMode: String = "ALL" // "ALL", "ROM", "SAVE"
  private var lastActionText: String = "Initializing"
  private var activeJob: Job? = null

  private val logLines = ArrayDeque<String>()
  private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

  companion object {
    private const val ACTION_USB_PERMISSION = "com.auroxaddon.app.USB_PERMISSION"
  }

  private var pendingUsbRetryAction: (() -> Unit)? = null
  private var usbPermissionInFlight: Boolean = false
  private var usbPermissionInFlightDevice: String? = null

  private fun ensureUsbAccessOrRequest(
    node: DiscoveredUsbNode,
    onGrantedRetry: (() -> Unit)? = null
  ): UsbFdSession? {
    val existing = UsbSessionManager.openDeviceFd(this, node)
    if (existing != null) return existing

    if (usbPermissionInFlight && usbPermissionInFlightDevice == node.deviceName) {
      if (onGrantedRetry != null) {
        pendingUsbRetryAction = onGrantedRetry
      }
      return null
    }
    pendingUsbRetryAction = onGrantedRetry
    val alreadyGranted = UsbSessionManager.requestAndroidUsbPermission(
      context = this,
      node = node,
      action = ACTION_USB_PERMISSION
    )
    if (alreadyGranted) {
      usbPermissionInFlight = false
      usbPermissionInFlightDevice = null
      return UsbSessionManager.openDeviceFd(this, node)
    }
    usbPermissionInFlight = true
    usbPermissionInFlightDevice = node.deviceName
    lastActionText = "Waiting for Android USB permission for ${node.deviceName}..."
    appendLog(lastActionText)
    updateBadgesAndTelemetry()
    return null
  }

  private val usbHotPlugReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      when (intent?.action) {
        UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
          lastActionText = "USB OTG device attached — scanning cartridge"
          appendLog(lastActionText)
          updateBadgesAndTelemetry()
          fetchFullCartridgeDetails(silentIfNoDevice = true)
        }
        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
          weArmed = false
          twoStepConfirmed = false
          cartIdentified = false
          cartMediaCategory = "UNAUDITED"
          cartGameTitle = ""
          cartCodeAndRegion = ""
          cartCicLabel = ""
          cartHeaderChecksums = ""
          cartFlashChipSummary = ""
          cartOnChipSaveStatus = "Not Scanned"
          usbPermissionInFlight = false
          usbPermissionInFlightDevice = null
          pendingUsbRetryAction = null
          lastActionText = "USB OTG device detached (/WE locked)"
          appendLog(lastActionText)
          updateBadgesAndTelemetry()
        }
        ACTION_USB_PERMISSION -> {
          usbPermissionInFlight = false
          usbPermissionInFlightDevice = null
          val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
          val retry = pendingUsbRetryAction
          pendingUsbRetryAction = null
          if (granted) {
            lastActionText = "Android USB permission granted"
            appendLog(lastActionText)
            updateBadgesAndTelemetry()
            retry?.invoke()
          } else {
            lastActionText = "Android USB permission denied by user"
            appendLog(lastActionText)
            updateBadgesAndTelemetry()
          }
        }
      }
    }
  }

  private fun describeRomHeader(bytes: ByteArray): String {
    if (bytes.size < 4) return "short(${bytes.size}B)"
    val magic = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
    val fmt = when (magic) {
      0x80371240.toInt() -> "Z64-BE"
      0x37804012 -> "V64-SW"
      0x40123780 -> "N64-LE"
      else -> "HDR-0x${Integer.toHexString(magic).uppercase(Locale.US)}"
    }
    val alignNote = if ((bytes.size and 1) == 0) "16b-aligned" else "ODD-LEN"
    return "$fmt,$alignNote"
  }

  private val selectSaveImageLauncher = registerForActivityResult(
    ActivityResultContracts.OpenDocument()
  ) { uri: Uri? ->
    if (uri == null) return@registerForActivityResult
    lifecycleScope.launch {
      val loaded = withContext(Dispatchers.IO) {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
        if (bytes == null || bytes.isEmpty()) null
        else Pair(uri.lastPathSegment ?: "save_data.sra", bytes)
      }
      if (loaded != null) {
        selectedSaveLabel = loaded.first
        selectedSaveBytesData = loaded.second
        val shaPrefix = WriteGuardManager.sha256Hex(loaded.second).take(10)
        txtSelectedSave.text = "Save File : ${loaded.first} (${loaded.second.size}B, $shaPrefix)"
        lastActionText = "Loaded save image ${loaded.first} (${loaded.second.size}B)"
      } else {
        lastActionText = "Selected save image is empty or unreadable"
      }
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }
  }

  private val selectOutputFolderLauncher = registerForActivityResult(
    ActivityResultContracts.OpenDocumentTree()
  ) { uri ->
    if (uri == null) return@registerForActivityResult
    runCatching {
      contentResolver.takePersistableUriPermission(
        uri,
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
      )
    }
    UsbSessionManager.setCustomOutputTreeUri(this@MainActivity, uri)
    lastActionText = "Output folder set: ${UsbSessionManager.describeOutputDestination(this@MainActivity)}"
    appendLog(lastActionText)
    updateBadgesAndTelemetry()
  }

  private val selectRomImageLauncher = registerForActivityResult(
    ActivityResultContracts.OpenDocument()
  ) { uri: Uri? ->
    if (uri == null) return@registerForActivityResult
    lifecycleScope.launch {
      val loaded = withContext(Dispatchers.IO) {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
        if (bytes == null || bytes.isEmpty()) null
        else Pair(uri.lastPathSegment ?: "rom_image.z64", bytes)
      }
      if (loaded != null) {
        selectedRomLabel = loaded.first
        selectedRomBytesData = loaded.second
        val shaPrefix = WriteGuardManager.sha256Hex(loaded.second).take(10)
        val hdrInfo = describeRomHeader(loaded.second)
        val dbMeta = N64CartDatabase.lookup(this@MainActivity, loaded.second)
        val meta = if (dbMeta != null && dbMeta.matchSource in setOf("CRC1/CRC2", "CODE4+VER", "CODE4", "PREFIX3")) {
          "${dbMeta.displayTitle} [${dbMeta.code4.ifEmpty { "----" }} | ${dbMeta.matchSource}]"
        } else {
          extractBigEndianTitleAndCode(loaded.second) ?: dbMeta?.displayTitle
        }
        val media = decodeMediaAndClock(loaded.second)
        val region = decodeN64Region(loaded.second)
        val cic = detectCicFromBootcode(loaded.second)
        val ep = formatEntryPoint(loaded.second)
        val crcs = formatHeaderChecksums(loaded.second)
        val metaParts = listOfNotNull(meta, media, region, cic, ep, crcs).joinToString(" | ")
        val metaSuffix = if (metaParts.isNotEmpty()) " | $metaParts" else ""
        txtSelectedRom.text = "ROM Image : ${loaded.first} (${loaded.second.size}B, $hdrInfo, $shaPrefix)$metaSuffix"
        lastActionText = "Loaded ROM ${loaded.first} [$hdrInfo]$metaSuffix"
      } else {
        lastActionText = "Selected ROM image is empty or unreadable"
      }
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)

    val contentGroup = findViewById<ViewGroup>(android.R.id.content)
    val rootScroll = contentGroup.getChildAt(0)
    if (rootScroll != null) {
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
    }

    badgeUsbStatus = findViewById(R.id.badgeUsbStatus)
    badgeWriteLock = findViewById(R.id.badgeWriteLock)
    cardProgress = findViewById(R.id.cardProgress)
    panelFirmwareSettings = findViewById(R.id.panelFirmwareSettings)
    panelUsageGuide = findViewById(R.id.panelUsageGuide)
    imgCartHero = findViewById(R.id.imgCartHero)
    txtCartHeroTitle = findViewById(R.id.txtCartHeroTitle)
    txtCartHeroSubtitle = findViewById(R.id.txtCartHeroSubtitle)
    badgeCartSlot = findViewById(R.id.badgeCartSlot)
    badgeCartType = findViewById(R.id.badgeCartType)
    txtCartDetailsBody = findViewById(R.id.txtCartDetailsBody)
    txtNextStepHint = findViewById(R.id.txtNextStepHint)
    txtProgressTitle = findViewById(R.id.txtProgressTitle)
    txtProgressDetail = findViewById(R.id.txtProgressDetail)
    progressBar = findViewById(R.id.progressBar)
    btnCancelOp = findViewById(R.id.btnCancelOp)
    statusText = findViewById(R.id.statusText)
    statusText.visibility = View.GONE
    txtTileUsb = findViewById(R.id.txtTileUsb)
    txtTileCart = findViewById(R.id.txtTileCart)
    txtTileFirmware = findViewById(R.id.txtTileFirmware)
    txtTileBackup = findViewById(R.id.txtTileBackup)
    txtLastAction = findViewById(R.id.txtLastAction)
    txtLastAction.visibility = View.GONE
    txtOutputFolder = findViewById(R.id.txtOutputFolder)
    txtEventLog = findViewById(R.id.txtEventLog)
    spinnerRomSize = findViewById(R.id.spinnerRomSize)
    txtSelectedRom = findViewById(R.id.txtSelectedRom)
    txtSelectedSave = findViewById(R.id.txtSelectedSave)

    setupSpinner()
    setupButtons()
    findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchSplitFolders)?.let { sw ->
      sw.isChecked = UsbSessionManager.isSplitSubfoldersEnabled(this)
      sw.setOnCheckedChangeListener { _, isChecked ->
        UsbSessionManager.setSplitSubfoldersEnabled(this, isChecked)
        updateBadgesAndTelemetry()
      }
    }
    setupMainTabs()

    val filter = IntentFilter().apply {
      addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
      addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
      addAction(ACTION_USB_PERMISSION)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      registerReceiver(usbHotPlugReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
      @Suppress("DEPRECATION")
      registerReceiver(usbHotPlugReceiver, filter)
    }

    appendLog("Pico Aurox Cart CFW v${BuildConfig.VERSION_NAME} initialized (/WE locked)")
    refreshSaveHistorySummary()
    updateBadgesAndTelemetry()
  }

  override fun onDestroy() {
    activeJob?.cancel()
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
      lastActionText = "Operation cancelled by user"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    val btnToggleGuide = findViewById<MaterialButton>(R.id.btnToggleGuide)
    btnToggleGuide.setOnClickListener {
      val show = panelUsageGuide.visibility != View.VISIBLE
      panelUsageGuide.visibility = if (show) View.VISIBLE else View.GONE
      if (show) {
        panelFirmwareSettings.visibility = View.GONE
        findViewById<MaterialButton>(R.id.btnToggleSettings).text = "Firmware"
      }
      btnToggleGuide.text = if (show) "Close" else "? Guide"
    }

    val btnToggleSettings = findViewById<MaterialButton>(R.id.btnToggleSettings)
    btnToggleSettings.setOnClickListener {
      val open = panelFirmwareSettings.visibility != View.VISIBLE
      panelFirmwareSettings.visibility = if (open) View.VISIBLE else View.GONE
      if (open) {
        panelUsageGuide.visibility = View.GONE
        findViewById<MaterialButton>(R.id.btnToggleGuide).text = "? Guide"
      }
      btnToggleSettings.text = if (open) "Hide" else "Firmware"
    }

    findViewById<MaterialButton>(R.id.btnRefresh).setOnClickListener {
      refreshSaveHistorySummary()
      lastActionText = "Scanning USB reader & cartridge..."
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
      fetchFullCartridgeDetails(silentIfNoDevice = false)
    }

    findViewById<MaterialButton>(R.id.btnQueryInfo).setOnClickListener {
      fetchFullCartridgeDetails(silentIfNoDevice = false)
    }

    findViewById<MaterialButton>(R.id.btnVerifyCart).setOnClickListener {
      runVendorQuery(cmd = NativeUsbBridge.CMD_VERIFY_ORIGINAL, label = "CMD_VERIFY_ORIGINAL") { rsp ->
        "CMD_VERIFY_ORIGINAL status=${rsp.getOrElse(16) { 0xFF.toByte() }.toInt() and 0xFF}"
      }
    }

    findViewById<MaterialButton>(R.id.btnProbeFlash).setOnClickListener {
      runVendorQuery(cmd = NativeUsbBridge.CMD_PROBE_FLASH, label = "CMD_PROBE_FLASH") { rsp ->
        "CMD_PROBE_FLASH status=${rsp.getOrElse(16) { 0xFF.toByte() }.toInt() and 0xFF}"
      }
    }

    findViewById<MaterialButton>(R.id.btnDumpHeader).setOnClickListener {
      val baseName = buildEmulatorBaseName()
      startDumpJob(region = 0, totalBytes = selectedRomBytes, prefix = "n64_rom", ext = "z64", exactBaseName = baseName)
    }

    findViewById<MaterialButton>(R.id.btnDumpSave).setOnClickListener {
      val spec = detectedSaveSpec
      val baseName = buildEmulatorBaseName()
      startDumpJob(region = spec.region, totalBytes = spec.bytes, prefix = "n64_save", ext = spec.ext, exactBaseName = baseName)
    }

    findViewById<MaterialButton>(R.id.btnDumpBoth).setOnClickListener {
      startDumpBothJob()
    }

    findViewById<MaterialButton>(R.id.btnFlashCustomBootsel).setOnClickListener {
      startBootselFlashJob(target = FirmwareTarget.CUSTOM_DUMPER, label = "Custom CFW UF2")
    }

    findViewById<MaterialButton>(R.id.btnFlashFactoryBootsel).setOnClickListener {
      startBootselFlashJob(target = FirmwareTarget.FACTORY_AUROX, label = "Factory Auroxin UF2")
    }

    findViewById<MaterialButton>(R.id.btnRebootBootsel).setOnClickListener {
      lifecycleScope.launch {
        val node = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { !it.isRp2040Bootloader }
        val pfd = if (node != null) ensureUsbAccessOrRequest(node) else null
        if (pfd != null) {
          val ok = withContext(Dispatchers.IO) {
            pfd.use { UsbSessionManager.sendRebootBootsel(it.fd) }
          }
          weArmed = false
          twoStepConfirmed = false
          lastActionText = if (ok) "Sent CMD_REBOOT_BOOTSEL (0x7F); /WE locked" else "CMD_REBOOT_BOOTSEL failed"
        } else {
          weArmed = false
          twoStepConfirmed = false
          lastActionText = "No active CFW USB device for CMD_REBOOT_BOOTSEL"
        }
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
      }
    }

    findViewById<MaterialButton>(R.id.btnStageBackupAndConfirm).setOnClickListener {
      val rec = verifiedBackup
      if (rec == null || !rec.backupFile.exists()) {
        twoStepConfirmed = false
        lastActionText = "Blocked: run ROM or Save dump first to create verified SHA-256 backup"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@setOnClickListener
      }
      twoStepConfirmed = true
      lastActionText = "Step 1 confirmed (${rec.sha256Hex.take(12)}...)"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnArmWrite).setOnClickListener {
      if (!WriteGuardManager.canArmWrite(twoStepConfirmed, verifiedBackup, cartIdentified, headerCrc32)) {
        lastActionText = "Arm blocked: requires backup + Step 1 confirm + identified cart CRC32"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@setOnClickListener
      }
      lifecycleScope.launch {
        val node = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { !it.isRp2040Bootloader }
        val pfd = if (node != null) ensureUsbAccessOrRequest(node) else null
        if (pfd == null) {
          lastActionText = "Arm blocked: no vendor USB FD available"
        } else {
          val ok = withContext(Dispatchers.IO) {
            pfd.use { UsbSessionManager.sendArmWrite(it.fd, seq = nextSeq(), cartHeaderCrc = headerCrc32) }
          }
          weArmed = ok
          lastActionText = if (ok) "/WE ARMED via CMD_ARM_WRITE" else "CMD_ARM_WRITE failed"
        }
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
      }
    }

    findViewById<MaterialButton>(R.id.btnDisarmWrite).setOnClickListener {
      twoStepConfirmed = false
      lifecycleScope.launch {
        val node = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { !it.isRp2040Bootloader }
        val pfd = if (node != null) ensureUsbAccessOrRequest(node) else null
        if (pfd != null) {
          withContext(Dispatchers.IO) {
            pfd.use { UsbSessionManager.sendDisarmWrite(it.fd, seq = nextSeq()) }
          }
        }
        weArmed = false
        lastActionText = "/WE LOCKED SAFE (GPIO 18 input pull-up)"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
      }
    }

    findViewById<MaterialButton>(R.id.btnSelectRomImage).setOnClickListener {
      selectRomImageLauncher.launch(arrayOf("application/octet-stream", "*/*"))
    }

    findViewById<MaterialButton>(R.id.btnFlashCartridge).setOnClickListener {
      startCartridgeFlashJob()
    }

    findViewById<MaterialButton>(R.id.btnSelectSaveImage).setOnClickListener {
      selectSaveImageLauncher.launch(arrayOf("application/octet-stream", "*/*"))
    }

    findViewById<MaterialButton>(R.id.btnSelectOutputFolder).setOnClickListener {
      selectOutputFolderLauncher.launch(null)
    }

    findViewById<MaterialButton>(R.id.btnResetOutputFolder).setOnClickListener {
      UsbSessionManager.setCustomOutputTreeUri(this, null)
      lastActionText = "Output folder reset to Downloads/PicoAuroxCartCFW"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnFlashSave).setOnClickListener {
      startSaveFlashJob()
    }

    findViewById<MaterialButton>(R.id.btnClearLog)?.setOnClickListener {
      logLines.clear()
      appendLog("Log cleared (/WE locked)")
      updateBadgesAndTelemetry()
    }

    findViewById<MaterialButton>(R.id.btnCopyLog).setOnClickListener {
      val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
      cm.setPrimaryClip(ClipData.newPlainText("PicoAuroxCartCFW Log", txtEventLog.text))
      lastActionText = "Copied diagnostics log to clipboard"
      updateBadgesAndTelemetry()
    }
  }

  private fun runVendorQuery(cmd: Int, label: String, parse: (ByteArray) -> String) {
    lifecycleScope.launch {
      val node = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { !it.isRp2040Bootloader }
      val pfd = if (node != null) {
        ensureUsbAccessOrRequest(node) {
          runVendorQuery(cmd = cmd, label = label, parse = parse)
        }
      } else null
      if (pfd == null) {
        lastActionText = "$label skipped: no vendor USB node attached"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@launch
      }
      val msg = withContext(Dispatchers.IO) {
        pfd.use {
          val rsp = when (cmd) {
            NativeUsbBridge.CMD_GET_INFO -> UsbSessionManager.sendGetInfo(it.fd, nextSeq())
            NativeUsbBridge.CMD_VERIFY_ORIGINAL -> UsbSessionManager.sendVerifyOriginal(it.fd, nextSeq())
            NativeUsbBridge.CMD_PROBE_FLASH -> UsbSessionManager.sendProbeFlash(it.fd, nextSeq())
            else -> null
          }
          if (rsp != null) parse(rsp) else "$label transport timeout/error"
        }
      }
      lastActionText = msg
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }
  }

  private fun cleanAsciiField(raw: String, fallback: String): String {
    val cleaned = raw.filter { ch -> ch.code in 0x20..0x7E }.trim()
    return if (cleaned.isNotEmpty()) cleaned else fallback
  }

  private fun toBigEndianPrefix(bytes: ByteArray, len: Int): ByteArray? {
    if (bytes.size < len) return null
    val magic = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
    return when (magic) {
      0x80371240.toInt() -> bytes.copyOf(len)
      0x37804012 -> {
        val out = ByteArray(len)
        var i = 0
        while (i + 1 < len) {
          out[i] = bytes[i + 1]
          out[i + 1] = bytes[i]
          i += 2
        }
        out
      }
      0x40123780 -> {
        val out = ByteArray(len)
        var i = 0
        while (i + 3 < len) {
          out[i] = bytes[i + 3]
          out[i + 1] = bytes[i + 2]
          out[i + 2] = bytes[i + 1]
          out[i + 3] = bytes[i]
          i += 4
        }
        out
      }
      else -> null
    }
  }

  private fun detectCicFromBootcode(bytes: ByteArray): String? {
    val bootBlock = toBigEndianPrefix(bytes, 0x1000) ?: return null
    var crc = 0xFFFFFFFFL
    for (idx in 0x40 until 0x1000) {
      crc = crc xor (bootBlock[idx].toLong() and 0xFFL)
      for (bit in 0 until 8) {
        crc = if ((crc and 1L) != 0L) {
          (crc ushr 1) xor 0xEDB88320L
        } else {
          crc ushr 1
        }
      }
    }
    val digest = (crc xor 0xFFFFFFFFL) and 0xFFFFFFFFL
    val name = when (digest) {
      0x6170A4A1L, 0x9AF30466L -> "CIC-6101"
      0x90BB6CB5L, 0x6D089C64L -> "CIC-6102"
      0x0B050EE0L, 0x211BA9FBL -> "CIC-6103"
      0x98BC2C86L, 0x520D9ABBL -> "CIC-6105"
      0xACC8580AL, 0x266C376CL -> "CIC-6106"
      0x12706049L -> "CIC-7101"
      0x0E018159L -> "CIC-8303"
      0xCD19FEF1L -> "CIC-iQue1"
      0xB98CED9AL -> "CIC-iQue2"
      0xE71C2766L -> "CIC-iQue3"
      else -> "CIC-0x${java.lang.Long.toHexString(digest).uppercase(Locale.US)}"
    }
    return name
  }

  private fun decodeMediaAndClock(bytes: ByteArray): String? {
    val hdr = toBigEndianPrefix(bytes, 0x40) ?: return null
    val mediaChar = (hdr[0x3B].toInt() and 0xFF).toChar()
    val media = when (mediaChar) {
      'N' -> "CART"
      'D' -> "64DD"
      'C' -> "EXPAND-CART"
      'E' -> "EXPAND-64DD"
      else -> "MED-$mediaChar"
    }
    val piByte = hdr[0x00].toInt() and 0xFF
    val piLabel = if (piByte == 0x80) {
      "PI-STD(0x80)"
    } else {
      "PI-0x${piByte.toString(16).uppercase(Locale.US).padStart(2, '0')}"
    }
    return "$media($piLabel)"
  }

  private fun formatEntryPoint(bytes: ByteArray): String? {
    val hdr = toBigEndianPrefix(bytes, 0x40) ?: return null
    val ep = ByteBuffer.wrap(hdr, 0x08, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
    val epHex = java.lang.Long.toHexString(ep).uppercase(Locale.US).padStart(8, '0')
    return "EP=0x$epHex"
  }

  private fun formatHeaderChecksums(bytes: ByteArray): String? {
    val hdr = toBigEndianPrefix(bytes, 0x40) ?: return null
    val buf = ByteBuffer.wrap(hdr, 0x10, 8).order(ByteOrder.BIG_ENDIAN)
    val crc1 = buf.int.toLong() and 0xFFFFFFFFL
    val crc2 = buf.int.toLong() and 0xFFFFFFFFL
    val c1Hex = java.lang.Long.toHexString(crc1).uppercase(Locale.US).padStart(8, '0')
    val c2Hex = java.lang.Long.toHexString(crc2).uppercase(Locale.US).padStart(8, '0')
    return "CRC=$c1Hex/$c2Hex"
  }

  private fun decodeN64Region(bytes: ByteArray): String? {
    val hdr = toBigEndianPrefix(bytes, 0x40) ?: return null
    val rawByte = hdr[0x3E].toInt() and 0xFF
    val ch = if (rawByte in 0x21..0x7E) rawByte.toChar() else '?'
    return when (ch) {
      'E' -> "NTSC-U"
      'J' -> "NTSC-J"
      'P' -> "PAL"
      'A' -> "ALL-NTSC"
      'D' -> "GERMANY"
      'F' -> "FRANCE"
      'I' -> "ITALY"
      'S' -> "SPAIN"
      'U' -> "AUSTRALIA"
      'Y' -> "iQue/CN"
      else -> "REG-$ch"
    }
  }

  private fun extractBigEndianTitleAndCode(bytes: ByteArray): String? {
    if (bytes.size < 0x40) return null
    val magic = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
    val be = when (magic) {
      0x80371240.toInt() -> bytes
      0x37804012 -> {
        val out = ByteArray(0x40)
        var i = 0
        while (i + 1 < 0x40) {
          out[i] = bytes[i + 1]
          out[i + 1] = bytes[i]
          i += 2
        }
        out
      }
      0x40123780 -> {
        val out = ByteArray(0x40)
        var i = 0
        while (i + 3 < 0x40) {
          out[i] = bytes[i + 3]
          out[i + 1] = bytes[i + 2]
          out[i + 2] = bytes[i + 1]
          out[i + 3] = bytes[i]
          i += 4
        }
        out
      }
      else -> return null
    }
    val title = cleanAsciiField(String(be, 0x20, 20, Charsets.ISO_8859_1), "")
    val code = cleanAsciiField(String(be, 0x3B, 4, Charsets.ISO_8859_1), "")
    val labelTitle = if (title.isNotEmpty()) title else "UNTITLED"
    val labelCode = if (code.isNotEmpty()) code else "----"
    return "$labelTitle [$labelCode]"
  }

  private fun swapBytes16(bytes: ByteArray): ByteArray {
    val out = bytes.copyOf()
    var i = 0
    while (i + 1 < out.size) {
      val tmp = out[i]
      out[i] = out[i + 1]
      out[i + 1] = tmp
      i += 2
    }
    return out
  }

  private fun swapWords32(bytes: ByteArray): ByteArray {
    val out = bytes.copyOf()
    var i = 0
    while (i + 3 < out.size) {
      val b0 = out[i]
      val b1 = out[i + 1]
      val b2 = out[i + 2]
      val b3 = out[i + 3]
      out[i] = b3
      out[i + 1] = b2
      out[i + 2] = b1
      out[i + 3] = b0
      i += 4
    }
    return out
  }

  private fun detectRomFormatLabel(bytes: ByteArray): String {
    if (bytes.size < 4) return "RAW"
    val magic = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
    return when (magic) {
      0x80371240.toInt() -> "Z64 (Big-Endian)"
      0x37804012 -> "V64 (Byte-Swapped)"
      0x40123780 -> "N64 (Word-Swapped)"
      else -> "UNKNOWN"
    }
  }

  private fun convertRomBytesToFormat(bytes: ByteArray, targetExt: String): Pair<ByteArray?, String> {
    if (bytes.isEmpty() || (bytes.size % 2) != 0) {
      return Pair(null, "ROM conversion requires non-empty even-byte data (got ${bytes.size}B)")
    }
    val beBytes = when (detectRomFormatLabel(bytes)) {
      "Z64 (Big-Endian)" -> bytes.copyOf()
      "V64 (Byte-Swapped)" -> swapBytes16(bytes)
      "N64 (Word-Swapped)" -> swapWords32(bytes)
      else -> bytes.copyOf()
    }
    return when (targetExt.lowercase()) {
      "z64" -> Pair(beBytes, "Converted to .z64 (Big-Endian)")
      "v64" -> Pair(swapBytes16(beBytes), "Converted to .v64 (Byte-Swapped)")
      "n64" -> {
        if ((beBytes.size % 4) != 0) {
          Pair(null, ".n64 word-swap requires 4-byte aligned length (got ${beBytes.size}B)")
        } else {
          Pair(swapWords32(beBytes), "Converted to .n64 (Word-Swapped)")
        }
      }
      else -> Pair(null, "Unsupported target ROM extension: .$targetExt")
    }
  }

  private fun convertSaveBytesToSize(bytes: ByteArray, targetBytes: Int): Pair<ByteArray?, String> {
    val validTargets = setOf(512, 2048, 32768, 131072)
    if (bytes.isEmpty()) {
      return Pair(null, "Save conversion requires non-empty save bytes")
    }
    if (targetBytes !in validTargets) {
      return Pair(null, "Unsupported target save size: ${targetBytes}B")
    }
    if (bytes.size == targetBytes) {
      return Pair(bytes.copyOf(), "Already ${targetBytes}B (no resize needed)")
    }
    val out = ByteArray(targetBytes) { 0xFF.toByte() }
    val copyLen = minOf(bytes.size, targetBytes)
    System.arraycopy(bytes, 0, out, 0, copyLen)
    val mode = if (bytes.size < targetBytes) {
      "Padded ${bytes.size}B -> ${targetBytes}B (0xFF fill)"
    } else {
      "Trimmed ${bytes.size}B -> ${targetBytes}B (high bytes dropped)"
    }
    return Pair(out, mode)
  }

  private fun cleanBaseName(raw: String): String {
    val afterSlash = raw.substringAfterLast('/').substringAfterLast(':')
    val noExt = afterSlash.substringBeforeLast('.')
    return noExt.replace(Regex("[^A-Za-z0-9. ()_-]"), "_").trim().ifEmpty { "converted_file" }
  }

  private fun writeConvertedArtifactWithSha256(baseName: String, ext: String, data: ByteArray): Pair<File, String>? {
    val outDir = File(filesDir, "converted_backups")
    if (!outDir.exists() && !outDir.mkdirs()) return null
    val safeBase = cleanBaseName(baseName)
    val fileName = "${safeBase}.${ext.lowercase()}"
    val shaFileName = "${fileName}.sha256"
    val outFile = File(outDir, fileName)
    outFile.writeBytes(data)
    val digest = WriteGuardManager.sha256Hex(data)
    File(outDir, shaFileName).writeText("$digest  $fileName\n")
    val isRom = ext.lowercase() in setOf("z64", "v64", "n64")
    val exportedLocation = UsbSessionManager.exportExistingFile(
      context = this,
      sourceFile = outFile,
      fileName = fileName,
      shaFileName = shaFileName,
      shaHex = digest,
      isRom = isRom
    )
    return Pair(outFile, exportedLocation)
  }

  private fun collectBackupFiles(): List<File> {
    val roots = listOf(
      File(filesDir, "backups"),
      File(filesDir, "verified_backups"),
      File(filesDir, "converted_backups"),
      File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PicoAuroxCartCFW"),
    )
    val found = mutableListOf<File>()
    for (root in roots) {
      if (root.exists() && root.isDirectory) {
        root.walkTopDown().maxDepth(2).forEach { f ->
          if (f.isFile && !f.name.endsWith(".sha256", ignoreCase = true)) {
            val lower = f.name.lowercase()
            if (lower.endsWith(".z64") || lower.endsWith(".v64") || lower.endsWith(".n64") ||
              lower.endsWith(".bin") || lower.endsWith(".eep") || lower.endsWith(".sra") ||
              lower.endsWith(".fla") || lower.endsWith(".sav")
            ) {
              found.add(f)
            }
          }
        }
      }
    }
    return found.distinctBy { it.absolutePath }.sortedByDescending { it.lastModified() }
  }

  private fun verifyPreFlashHardwareFormat(forRom: Boolean, bytes: ByteArray): Pair<Boolean, String> {
    if (bytes.isEmpty()) {
      return Pair(false, "Selected image is empty")
    }
    if (!cartIdentified || headerCrc32 == 0) {
      return Pair(false, "Identify a seated cartridge first before flashing hardware")
    }
    return if (forRom) {
      if (cartMediaCategory == "ORIGINAL") {
        return Pair(false, "Target cartridge is not writable flash (MaskROM / locked); flashing blocked")
      }
      if ((bytes.size % 2) != 0) {
        return Pair(false, "ROM byte size (${bytes.size}B) is odd; 16-bit bus requires even length")
      }
      val (normalized, mode) = normalizeToBigEndianZ64(bytes)
      if (normalized.size < 4) {
        return Pair(false, "ROM too small for N64 header check")
      }
      Pair(true, "ROM hardware format OK ($mode, ${normalized.size}B, writable cart)")
    } else {
      val expectedBytes = detectedSaveSpec.bytes.toInt()
      if (expectedBytes <= 0) {
        return Pair(false, "No save region/size detected on connected cartridge")
      }
      if (bytes.size != expectedBytes) {
        return Pair(
          false,
          "Save size ${bytes.size}B does not match detected cart save (${detectedSaveSpec.label}, ${expectedBytes}B)"
        )
      }
      Pair(true, "Save hardware format OK (${detectedSaveSpec.label}, ${bytes.size}B)")
    }
  }

  private fun populateBackupsAndConversionsTab(
    container: android.widget.LinearLayout,
    onSwitchToBackupWrite: () -> Unit,
  ) {
    container.removeAllViews()
    val dp = resources.displayMetrics.density
    val pad = (12 * dp).toInt()
    container.setPadding(pad, pad, pad, (24 * dp).toInt())

    fun makeCard(): com.google.android.material.card.MaterialCardView {
      return com.google.android.material.card.MaterialCardView(this).apply {
        setCardBackgroundColor(getColor(R.color.bg_card))
        radius = 12 * dp
        strokeColor = getColor(R.color.stroke_subtle)
        strokeWidth = (1 * dp).toInt()
        layoutParams = android.widget.LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = (10 * dp).toInt() }
      }
    }

    fun makeCardBody(): android.widget.LinearLayout {
      return android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
      }
    }

    fun sectionLabel(text: String): TextView {
      return TextView(this).apply {
        this.text = text
        textSize = 11f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(getColor(android.R.color.holo_blue_light))
        setPadding(0, 0, 0, (6 * dp).toInt())
      }
    }

    // ── STEP 1: SELECT FILE ────────────────────────────────────────────────
    val step1Card = makeCard()
    val step1Body = makeCardBody()
    step1Body.addView(sectionLabel("1 · SELECT FILE (ROM OR SAVE)"))

    val activeBytes = if (toolsSelectedIsSave) selectedSaveBytesData else selectedRomBytesData
    val activeLabel = if (toolsSelectedIsSave) selectedSaveLabel else selectedRomLabel
    val activeInfo = if (activeBytes != null) {
      val kind = if (toolsSelectedIsSave) "SAVE · ${formatByteSizeShort(activeBytes.size.toLong())}" else "ROM · ${detectRomFormatLabel(activeBytes)} · ${formatByteSizeShort(activeBytes.size.toLong())}"
      "$activeLabel\n$kind"
    } else {
      "No file selected yet. Browse storage or tap a backup below."
    }

    step1Body.addView(TextView(this).apply {
      text = activeInfo
      textSize = 12.5f
      setTextColor(getColor(R.color.text_primary))
      setPadding(0, 0, 0, (8 * dp).toInt())
    })

    val pickRow = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.HORIZONTAL
    }
    pickRow.addView(MaterialButton(this).apply {
      text = "Browse ROM"
      textSize = 11.5f
      layoutParams = android.widget.LinearLayout.LayoutParams(0, (40 * dp).toInt(), 1f).apply { marginEnd = (6 * dp).toInt() }
      insetTop = 0; insetBottom = 0
      setOnClickListener {
        toolsSelectedIsSave = false
        selectRomImageLauncher.launch(arrayOf("application/octet-stream", "*/*"))
      }
    })
    pickRow.addView(MaterialButton(this).apply {
      text = "Browse Save"
      textSize = 11.5f
      layoutParams = android.widget.LinearLayout.LayoutParams(0, (40 * dp).toInt(), 1f).apply { marginEnd = (6 * dp).toInt() }
      insetTop = 0; insetBottom = 0
      setOnClickListener {
        toolsSelectedIsSave = true
        selectSaveImageLauncher.launch(arrayOf("application/octet-stream", "*/*"))
      }
    })
    pickRow.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Refresh"
      textSize = 11.5f
      layoutParams = android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (40 * dp).toInt())
      insetTop = 0; insetBottom = 0
      setOnClickListener { populateBackupsAndConversionsTab(container, onSwitchToBackupWrite) }
    })
    step1Body.addView(pickRow)
    step1Card.addView(step1Body)
    container.addView(step1Card)

    // ── STEP 2: CONVERT & EXPORT ───────────────────────────────────────────
    val step2Card = makeCard()
    val step2Body = makeCardBody()
    step2Body.addView(sectionLabel("2 · CONVERT & EXPORT TO FOLDER"))

    val destLabel = UsbSessionManager.describeOutputDestination(this)
    step2Body.addView(TextView(this).apply {
      text = "Export Folder: $destLabel"
      textSize = 11.5f
      setTextColor(getColor(R.color.text_secondary))
      setPadding(0, 0, 0, (6 * dp).toInt())
    })

    if (!toolsSelectedIsSave) {
      val romRow = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
      for (ext in listOf("z64", "v64", "n64")) {
        romRow.addView(MaterialButton(this).apply {
          text = ".$ext"
          textSize = 12f
          isEnabled = selectedRomBytesData != null
          alpha = if (isEnabled) 1f else 0.45f
          layoutParams = android.widget.LinearLayout.LayoutParams(0, (40 * dp).toInt(), 1f).apply { marginEnd = (6 * dp).toInt() }
          insetTop = 0; insetBottom = 0
          setOnClickListener {
            val cur = selectedRomBytesData ?: return@setOnClickListener
            val (converted, msg) = convertRomBytesToFormat(cur, ext)
            if (converted == null) {
              lastActionText = "ROM conversion failed: $msg"
              appendLog(lastActionText); updateBadgesAndTelemetry(); return@setOnClickListener
            }
            val outPair = writeConvertedArtifactWithSha256(selectedRomLabel, ext, converted)
            selectedRomBytesData = converted
            selectedRomLabel = outPair?.first?.name ?: "${selectedRomLabel.substringBeforeLast('.')}.$ext"
            val exportPath = outPair?.second ?: selectedRomLabel
            txtSelectedRom.text = "ROM Image : $selectedRomLabel (${converted.size}B, ${detectRomFormatLabel(converted)})"
            lastActionText = "$msg -> $exportPath (.sha256 written)"
            appendLog(lastActionText); updateBadgesAndTelemetry()
            populateBackupsAndConversionsTab(container, onSwitchToBackupWrite)
          }
        })
      }
      step2Body.addView(romRow)
    } else {
      val saveSpecs = listOf(
        Triple(512, "EEP 4K", "eep"),
        Triple(2048, "EEP 16K", "eep"),
        Triple(32768, "SRAM 32K", "sra"),
        Triple(131072, "FLASH 128K", "fla"),
      )
      val r1 = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
      val r2 = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
      saveSpecs.forEachIndexed { idx, (sz, label, ext) ->
        val btn = MaterialButton(this).apply {
          text = "$label (${sz}B)"
          textSize = 11f
          isEnabled = selectedSaveBytesData != null
          alpha = if (isEnabled) 1f else 0.45f
          layoutParams = android.widget.LinearLayout.LayoutParams(0, (40 * dp).toInt(), 1f).apply { marginEnd = (6 * dp).toInt() }
          insetTop = 0; insetBottom = 0
          setOnClickListener {
            val cur = selectedSaveBytesData ?: return@setOnClickListener
            val (converted, msg) = convertSaveBytesToSize(cur, sz)
            if (converted == null) {
              lastActionText = "Save conversion failed: $msg"
              appendLog(lastActionText); updateBadgesAndTelemetry(); return@setOnClickListener
            }
            val outPair = writeConvertedArtifactWithSha256(selectedSaveLabel, ext, converted)
            selectedSaveBytesData = converted
            selectedSaveLabel = outPair?.first?.name ?: "${selectedSaveLabel.substringBeforeLast('.')}.$ext"
            val exportPath = outPair?.second ?: selectedSaveLabel
            txtSelectedSave.text = "Save File : $selectedSaveLabel (${converted.size}B)"
            lastActionText = "$msg -> $exportPath (.sha256 written)"
            appendLog(lastActionText); updateBadgesAndTelemetry()
            populateBackupsAndConversionsTab(container, onSwitchToBackupWrite)
          }
        }
        if (idx < 2) r1.addView(btn) else r2.addView(btn)
      }
      step2Body.addView(r1)
      step2Body.addView(r2)
    }

    val destRow = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.HORIZONTAL
      setPadding(0, (8 * dp).toInt(), 0, 0)
    }
    destRow.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Change Folder"
      textSize = 11.5f
      layoutParams = android.widget.LinearLayout.LayoutParams(0, (38 * dp).toInt(), 1f).apply { marginEnd = (6 * dp).toInt() }
      insetTop = 0; insetBottom = 0
      setOnClickListener { selectOutputFolderLauncher.launch(UsbSessionManager.getCustomOutputTreeUri(this@MainActivity)) }
    })
    destRow.addView(MaterialButton(this).apply {
      text = "Use in Write Tab"
      textSize = 11.5f
      isEnabled = activeBytes != null
      alpha = if (isEnabled) 1f else 0.45f
      layoutParams = android.widget.LinearLayout.LayoutParams(0, (38 * dp).toInt(), 1f)
      insetTop = 0; insetBottom = 0
      setOnClickListener { onSwitchToBackupWrite() }
    })
    step2Body.addView(destRow)
    step2Card.addView(step2Body)
    container.addView(step2Card)

    // ── STEP 3: LOCAL BACKUPS ──────────────────────────────────────────────
    val listHeader = TextView(this).apply {
      text = "SAVED BACKUPS (TAP TO SELECT)"
      textSize = 11f
      setTypeface(typeface, android.graphics.Typeface.BOLD)
      setTextColor(getColor(android.R.color.holo_orange_light))
      setPadding((4 * dp).toInt(), (4 * dp).toInt(), 0, (6 * dp).toInt())
    }
    container.addView(listHeader)

    val filterRow = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.HORIZONTAL
      setPadding(0, 0, 0, (8 * dp).toInt())
    }
    val filterOptions = listOf(
      "ALL" to "All",
      "ROM" to "ROMs",
      "SAVE" to "Saves",
    )
    filterOptions.forEachIndexed { idx, (mode, label) ->
      val isSelected = backupFilterMode == mode
      val btnStyle = if (isSelected) {
        com.google.android.material.R.attr.materialButtonStyle
      } else {
        com.google.android.material.R.attr.materialButtonOutlinedStyle
      }
      filterRow.addView(MaterialButton(this, null, btnStyle).apply {
        text = label
        textSize = 11.5f
        insetTop = 0
        insetBottom = 0
        layoutParams = android.widget.LinearLayout.LayoutParams(
          0,
          (34 * dp).toInt(),
          1f,
        ).apply {
          if (idx < filterOptions.lastIndex) marginEnd = (6 * dp).toInt()
        }
        setOnClickListener {
          if (backupFilterMode != mode) {
            backupFilterMode = mode
            populateBackupsAndConversionsTab(container, onSwitchToBackupWrite)
          }
        }
      })
    }
    container.addView(filterRow)

    val allBackups = collectBackupFiles()
    val filteredBackups = allBackups.filter { file ->
      val isSave = file.name.lowercase().let {
        it.endsWith(".eep") || it.endsWith(".sra") || it.endsWith(".fla") || it.endsWith(".sav")
      }
      when (backupFilterMode) {
        "ROM" -> !isSave
        "SAVE" -> isSave
        else -> true
      }
    }

    if (filteredBackups.isEmpty()) {
      val emptyMsg = when (backupFilterMode) {
        "ROM" -> "No ROM backups found yet."
        "SAVE" -> "No save backups found yet."
        else -> "No backups found yet."
      }
      container.addView(TextView(this).apply {
        text = emptyMsg
        textSize = 12f
        setTextColor(getColor(R.color.text_secondary))
        setPadding((4 * dp).toInt(), (4 * dp).toInt(), 0, 0)
      })
      return
    }

    for (file in filteredBackups.take(25)) {
      val isSave = file.name.lowercase().let {
        it.endsWith(".eep") || it.endsWith(".sra") || it.endsWith(".fla") || it.endsWith(".sav")
      }
      val isActiveRow = if (isSave) {
        toolsSelectedIsSave && selectedSaveLabel == file.name && selectedSaveBytesData != null
      } else {
        !toolsSelectedIsSave && selectedRomLabel == file.name && selectedRomBytesData != null
      }

      val card = makeCard().apply {
        if (isActiveRow) {
          strokeColor = getColor(android.R.color.holo_blue_light)
          strokeWidth = (2 * dp).toInt()
        }
      }
      val body = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding((12 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
      }
      val textCol = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
          marginEnd = (8 * dp).toInt()
        }
      }
      textCol.addView(TextView(this).apply {
        text = file.name
        textSize = 12f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        setTypeface(typeface, if (isActiveRow) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        setTextColor(getColor(R.color.text_primary))
      })
      val sizeLabel = formatByteSizeShort(file.length())
      textCol.addView(TextView(this).apply {
        text = "${if (isSave) "SAVE" else "ROM"} · $sizeLabel"
        textSize = 11f
        setTextColor(
          if (isActiveRow) getColor(android.R.color.holo_blue_light)
          else getColor(R.color.text_secondary)
        )
      })
      body.addView(textCol)

      val btnStyle = if (isActiveRow) {
        com.google.android.material.R.attr.materialButtonStyle
      } else {
        com.google.android.material.R.attr.materialButtonOutlinedStyle
      }
      body.addView(MaterialButton(this, null, btnStyle).apply {
        text = if (isActiveRow) "Selected ✓" else "Select"
        textSize = 11f
        insetTop = 0
        insetBottom = 0
        layoutParams = android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (36 * dp).toInt())
        setOnClickListener {
          val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@setOnClickListener
          toolsSelectedIsSave = isSave
          if (isSave) {
            selectedSaveLabel = file.name
            selectedSaveBytesData = bytes
            txtSelectedSave.text = "Save File : ${file.name} (${formatByteSizeShort(bytes.size.toLong())})"
          } else {
            selectedRomLabel = file.name
            selectedRomBytesData = bytes
            txtSelectedRom.text = "ROM Image : ${file.name} (${formatByteSizeShort(bytes.size.toLong())}, ${detectRomFormatLabel(bytes)})"
          }
          lastActionText = "Selected ${file.name} (${formatByteSizeShort(bytes.size.toLong())})"
          appendLog(lastActionText)
          updateBadgesAndTelemetry()
          populateBackupsAndConversionsTab(container, onSwitchToBackupWrite)
        }
      })
      card.addView(body)
      container.addView(card)
    }
  }

  private fun normalizeToBigEndianZ64(bytes: ByteArray): Pair<ByteArray, String> {
    if (bytes.size < 4) return Pair(bytes, "RAW")
    val magic = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
    return when (magic) {
      0x80371240.toInt() -> Pair(bytes, "Z64-BE")
      0x37804012 -> {
        val out = bytes.copyOf()
        var i = 0
        while (i + 1 < out.size) {
          val tmp = out[i]
          out[i] = out[i + 1]
          out[i + 1] = tmp
          i += 2
        }
        Pair(out, "V64-SW->Z64-BE")
      }
      0x40123780 -> {
        val out = bytes.copyOf()
        var i = 0
        while (i + 3 < out.size) {
          val b0 = out[i]
          val b1 = out[i + 1]
          val b2 = out[i + 2]
          val b3 = out[i + 3]
          out[i] = b3
          out[i + 1] = b2
          out[i + 2] = b1
          out[i + 3] = b0
          i += 4
        }
        Pair(out, "N64-LE->Z64-BE")
      }
      else -> Pair(bytes, "RAW")
    }
  }

  private fun startSaveFlashJob() {
    val img = selectedSaveBytesData
    if (img == null || img.isEmpty()) {
      lastActionText = "Save flash blocked: select a save image first"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
      return
    }
    val validSaveSizes = setOf(512, 2048, 32768, 131072)
    if (img.size !in validSaveSizes) {
      lastActionText = "Save flash blocked: unexpected size ${img.size}B (expected 512/2048/32768/131072B)"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
      return
    }
    val (saveFmtOk, saveFmtReason) = verifyPreFlashHardwareFormat(forRom = false, bytes = img)
    if (!saveFmtOk) {
      lastActionText = "Save flash blocked: $saveFmtReason"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
      return
    }
    if (!weArmed || !WriteGuardManager.canArmWrite(twoStepConfirmed, verifiedBackup, cartIdentified, headerCrc32)) {
      lastActionText = "Save flash blocked: requires verified backup + Step 1 confirm + identified cart + /WE ARMED"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
      return
    }
    activeJob?.cancel()
    activeJob = lifecycleScope.launch {
      val node = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { !it.isRp2040Bootloader }
      val pfd = if (node != null) ensureUsbAccessOrRequest(node) else null
      if (pfd == null) {
        weArmed = false
        lastActionText = "Save flash blocked: no active vendor USB device; /WE locked"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@launch
      }

      cardProgress.visibility = View.VISIBLE
      txtProgressTitle.text = "Flashing Save $selectedSaveLabel"
      progressBar.progress = 0
      txtProgressDetail.text = "0 / ${img.size} bytes (0%)"

      val res = withContext(Dispatchers.IO) {
        pfd.use { descriptor ->
          val targetSaveRegion = when (img.size) {
            512, 2048 -> 2
            131072 -> 3
            else -> 1
          }
          UsbSessionManager.flashImageWithVerification(
            fd = descriptor.fd,
            region = targetSaveRegion,
            imageBytes = img,
            startSeq = nextSeq(),
            isCancelled = { !coroutineContext[Job]?.isActive!! },
            onProgress = { done, total ->
              runOnUiThread {
                val pct = ((done * 100L) / total).toInt()
                progressBar.progress = ((done * 1000L) / total).toInt()
                txtProgressDetail.text = "$done / $total bytes ($pct%)"
              }
            }
          )
        }
      }

      weArmed = false
      twoStepConfirmed = false
      cardProgress.visibility = View.GONE
      lastActionText = res.fold(
        onSuccess = { written -> "Flashed & verified $written save bytes ($selectedSaveLabel); /WE locked" },
        onFailure = { err -> "Save flash aborted: ${err.message} (/WE locked)" }
      )
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }
  }

  private fun startCartridgeFlashJob() {
    val img = selectedRomBytesData
    if (img == null || img.isEmpty()) {
      lastActionText = "Flash blocked: select a .z64/.bin ROM image first"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
      return
    }
    val (romFmtOk, romFmtReason) = verifyPreFlashHardwareFormat(forRom = true, bytes = img)
    if (!romFmtOk) {
      lastActionText = "Flash blocked: $romFmtReason"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
      return
    }
    if (!weArmed || !WriteGuardManager.canArmWrite(twoStepConfirmed, verifiedBackup, cartIdentified, headerCrc32)) {
      lastActionText = "Flash blocked: requires verified backup + Step 1 confirm + identified cart + /WE ARMED"
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
      return
    }
    activeJob?.cancel()
    activeJob = lifecycleScope.launch {
      val node = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { !it.isRp2040Bootloader }
      val pfd = if (node != null) ensureUsbAccessOrRequest(node) else null
      if (pfd == null) {
        weArmed = false
        lastActionText = "Flash blocked: no active vendor USB device; /WE locked"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@launch
      }

      cardProgress.visibility = View.VISIBLE
      txtProgressTitle.text = "Flashing $selectedRomLabel"
      progressBar.progress = 0
      txtProgressDetail.text = "0 / ${img.size} bytes (0%)"

      val (txBytes, normMode) = withContext(Dispatchers.Default) {
        normalizeToBigEndianZ64(img)
      }
      appendLog("Flash bus mode: $normMode (${txBytes.size}B)")
      val res = withContext(Dispatchers.IO) {
        pfd.use { descriptor ->
          UsbSessionManager.flashImageWithVerification(
            fd = descriptor.fd,
            region = 0,
            imageBytes = txBytes,
            startSeq = nextSeq(),
            isCancelled = { !coroutineContext[Job]?.isActive!! },
            onProgress = { done, total ->
              runOnUiThread {
                val pct = ((done * 100L) / total).toInt()
                progressBar.progress = ((done * 1000L) / total).toInt()
                txtProgressDetail.text = "$done / $total bytes ($pct%)"
              }
            }
          )
        }
      }

      weArmed = false
      twoStepConfirmed = false
      cardProgress.visibility = View.GONE
      lastActionText = res.fold(
        onSuccess = { written -> "Flashed & verified $written bytes [$normMode] ($selectedRomLabel); /WE locked" },
        onFailure = { err -> "Flash aborted [$normMode]: ${err.message} (/WE locked)" }
      )
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }
  }

  private fun formatByteSizeShort(bytes: Long): String = when {
    bytes <= 0L -> "0 B"
    bytes < 1024L -> "$bytes B"
    bytes % (1024L * 1024L) == 0L -> "${bytes / (1024L * 1024L)} MB"
    bytes % 1024L == 0L -> "${bytes / 1024L} KB"
    else -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
  }

  private fun startDumpBothJob() {
    activeJob?.cancel()
    activeJob = lifecycleScope.launch {
      val node = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { !it.isRp2040Bootloader }
      val pfd = if (node != null) ensureUsbAccessOrRequest(node) else null
      if (pfd == null) {
        lastActionText = "Dump Both blocked: no vendor USB node attached"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@launch
      }

      val spec = detectedSaveSpec
      val saveTotal = spec.bytes
      val romTotal = selectedRomBytes
      val baseName = buildEmulatorBaseName()

      cardProgress.visibility = View.VISIBLE
      txtProgressTitle.text = "Dumping ROM + Save (${formatByteSizeShort(romTotal)} + ${formatByteSizeShort(saveTotal)})"
      progressBar.progress = 0
      txtProgressDetail.text = "Starting..."

      val bothResult = withContext(Dispatchers.IO) {
        pfd.use { descriptor ->
          val fd = descriptor.fd
          val romRes = UsbSessionManager.dumpRegionToExports(
            context = this@MainActivity,
            fd = fd,
            region = 0,
            totalBytes = romTotal,
            filePrefix = "n64_rom",
            extension = "z64",
            exactExportBaseName = baseName,
            isCancelled = { !coroutineContext[Job]?.isActive!! },
            onProgress = { done, total ->
              runOnUiThread {
                val pct = ((done * 100L) / total).toInt()
                val grandTotal = (romTotal + saveTotal).coerceAtLeast(1L)
                progressBar.progress = ((done * 1000L) / grandTotal).toInt()
                txtProgressDetail.text = "ROM $done / $total bytes ($pct%)"
              }
            }
          )
          if (romRes.isFailure || saveTotal <= 0L) {
            romRes to null
          } else {
            val saveRes = UsbSessionManager.dumpRegionToExports(
              context = this@MainActivity,
              fd = fd,
              region = spec.region,
              totalBytes = saveTotal,
              filePrefix = "n64_save",
              extension = spec.ext,
              exactExportBaseName = baseName,
              isCancelled = { !coroutineContext[Job]?.isActive!! },
              onProgress = { done, total ->
                runOnUiThread {
                  val pct = ((done * 100L) / total).toInt()
                  val grandTotal = (romTotal + saveTotal).coerceAtLeast(1L)
                  progressBar.progress = (((romTotal + done) * 1000L) / grandTotal).toInt()
                  txtProgressDetail.text = "Save $done / $total bytes ($pct%)"
                }
              }
            )
            romRes to saveRes
          }
        }
      }

      cardProgress.visibility = View.GONE
      val romRes = bothResult.first
      val saveRes = bothResult.second
      val summary = buildString {
        append(romRes.fold(
          onSuccess = { r -> "Saved ${r.locationLabel} (${r.sha256Hex.take(12)}...)" },
          onFailure = { err -> "ROM failed: ${err.message}" }
        ))
        if (saveRes != null) {
          append(" | ")
          append(saveRes.fold(
            onSuccess = { r -> "Saved ${r.locationLabel} (${r.sha256Hex.take(12)}...)" },
            onFailure = { err -> "Save failed: ${err.message}" }
          ))
        } else if (saveTotal <= 0L) {
          append(" | Save skipped (no save type detected)")
        } else {
          append(" | Save skipped (ROM failed)")
        }
      }
      if (romRes.isSuccess || saveRes?.isSuccess == true) {
        refreshSaveHistorySummary()
      }
      lastActionText = summary
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }
  }

  private fun startDumpJob(region: Int, totalBytes: Long, prefix: String, ext: String, exactBaseName: String? = null) {
    activeJob?.cancel()
    activeJob = lifecycleScope.launch {
      val node = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { !it.isRp2040Bootloader }
      val pfd = if (node != null) ensureUsbAccessOrRequest(node) else null
      if (pfd == null) {
        lastActionText = "Dump blocked: no vendor USB node attached"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@launch
      }

      val displayLabel = if (!exactBaseName.isNullOrBlank()) "$exactBaseName.$ext" else "$prefix.$ext"
      cardProgress.visibility = View.VISIBLE
      txtProgressTitle.text = "Dumping ${formatByteSizeShort(totalBytes)} ($displayLabel)"
      progressBar.progress = 0
      txtProgressDetail.text = "0 / $totalBytes bytes (0%)"

      val result = withContext(Dispatchers.IO) {
        pfd.use { descriptor ->
          UsbSessionManager.dumpRegionToExports(
            context = this@MainActivity,
            fd = descriptor.fd,
            region = region,
            totalBytes = totalBytes,
            filePrefix = prefix,
            extension = ext,
            exactExportBaseName = exactBaseName,
            isCancelled = { !coroutineContext[Job]?.isActive!! },
            onProgress = { done, total ->
              runOnUiThread {
                val pct = ((done * 100L) / total).toInt()
                progressBar.progress = ((done * 1000L) / total).toInt()
                txtProgressDetail.text = "$done / $total bytes ($pct%)"
              }
            }
          )
        }
      }

      cardProgress.visibility = View.GONE
      result.fold(
        onSuccess = { exp ->
          verifiedBackup = exp.backupRecord
          lastVerifiedDumpName = exp.fileName
          refreshSaveHistorySummary()
          lastActionText = "Saved ${exp.locationLabel} (${exp.sha256Hex.take(12)}...)"
        },
        onFailure = { err ->
          lastActionText = "Dump failed: ${err.message}"
        }
      )
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }
  }

  private fun startBootselFlashJob(target: FirmwareTarget, label: String) {
    activeJob?.cancel()
    activeJob = lifecycleScope.launch {
      val bootselNode = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { it.isRp2040Bootloader }
      if (bootselNode == null) {
        lastActionText = "$label flash blocked: no RP2040 BOOTSEL device detected"
        appendLog(lastActionText)
        updateBadgesAndTelemetry()
        return@launch
      }

      val preflightSession = ensureUsbAccessOrRequest(bootselNode) {
        startBootselFlashJob(target = target, label = label)
      }
      if (preflightSession == null) {
        return@launch
      }
      preflightSession.close()

      cardProgress.visibility = View.VISIBLE
      txtProgressTitle.text = "Flashing $label"
      progressBar.progress = 400
      txtProgressDetail.text = "Sending UF2 blocks over USB MSC BOT..."

      val res = withContext(Dispatchers.IO) {
        UsbSessionManager.flashBootselTarget(
          context = this@MainActivity,
                    node = bootselNode,
          target = target
        )
      }

      cardProgress.visibility = View.GONE
      lastActionText = res.fold(
        onSuccess = { blocks -> "$label flashed ($blocks UF2 blocks)" },
        onFailure = { err -> "$label flash failed: ${err.message}" }
      )
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }
  }

  private var bindingInFlight = false

  private fun refreshSaveHistorySummary() {
    val entries = mutableListOf<Pair<Long, String>>()
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    val internalDir = File(filesDir, "verified_backups")
    if (internalDir.exists()) {
      internalDir.listFiles()
        ?.filter { it.isFile && !it.name.endsWith(".sha256") }
        ?.forEach { f ->
          val ts = fmt.format(Date(f.lastModified()))
          val sizeLabel = formatByteSizeShort(f.length())
          entries.add(f.lastModified() to "${f.name} ($sizeLabel) · $ts")
        }
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      runCatching {
        val projection = arrayOf(
          MediaStore.MediaColumns.DISPLAY_NAME,
          MediaStore.MediaColumns.SIZE,
          MediaStore.MediaColumns.DATE_MODIFIED,
          MediaStore.MediaColumns.RELATIVE_PATH
        )
        val sel = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("%PicoAuroxCartCFW%")
        contentResolver.query(
          MediaStore.Downloads.EXTERNAL_CONTENT_URI,
          projection,
          sel,
          args,
          "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        )?.use { cursor ->
          val idxName = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
          val idxSize = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
          val idxMod = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
          while (cursor.moveToNext()) {
            val name = cursor.getString(idxName) ?: continue
            if (name.endsWith(".sha256")) continue
            if (entries.any { it.second.startsWith("$name ") }) continue
            val size = cursor.getLong(idxSize)
            val modMs = cursor.getLong(idxMod) * 1000L
            val ts = fmt.format(Date(modMs))
            val sizeLabel = formatByteSizeShort(size)
            entries.add(modMs to "$name ($sizeLabel) · $ts")
          }
        }
      }
    }

    cartSaveHistoryLines = entries
      .sortedByDescending { it.first }
      .take(4)
      .map { it.second }
  }

  private fun fetchFullCartridgeDetails(silentIfNoDevice: Boolean) {
    lifecycleScope.launch {
      val node = UsbSessionManager.findCandidateDevices(this@MainActivity).firstOrNull { !it.isRp2040Bootloader }
      val pfd = if (node != null) {
        ensureUsbAccessOrRequest(node) {
          fetchFullCartridgeDetails(silentIfNoDevice = silentIfNoDevice)
        }
      } else null
      if (pfd == null) {
        if (!silentIfNoDevice) {
          lastActionText = "Scan skipped: no Auroxin CFW USB device attached"
          appendLog(lastActionText)
          updateBadgesAndTelemetry()
        }
        return@launch
      }

      val summary = withContext(Dispatchers.IO) {
        pfd.use { descriptor ->
          val fd = descriptor.fd

          val infoRsp = UsbSessionManager.sendGetInfo(fd, nextSeq())
          if (infoRsp == null || infoRsp.size < 17 + 16) {
            return@use "Reader timeout on CMD_GET_INFO"
          }
          appendLog("DBG INFO len=${infoRsp.size} hex=${infoRsp.take(33).joinToString(" ") { "%02x".format(it) }}")
          val infoState = infoRsp[17 + 4].toInt() and 0xFF
          val armedByte = infoRsp[17 + 5].toInt() and 0xFF
          val infoCrc = ByteBuffer.wrap(infoRsp, 17 + 12, 4).order(ByteOrder.LITTLE_ENDIAN).int
          weArmed = (armedByte != 0)

          val verRsp = UsbSessionManager.sendVerifyOriginal(fd, nextSeq())
          if (verRsp != null) {
            appendLog("DBG VER len=${verRsp.size} hex=${verRsp.take(33).joinToString(" ") { "%02x".format(it) }}")
          }
          var isOrigMaskRom = false
          var cfiDetected = false
          var saveHint = 0
          var finalState = infoState
          var finalCrc = infoCrc
          hwDetectedRomBytes = 0L
          if (verRsp != null && verRsp.size >= 17 + 16) {
            finalState = verRsp[17 + 0].toInt() and 0xFF
            isOrigMaskRom = (verRsp[17 + 1].toInt() and 0xFF) != 0
            cfiDetected = (verRsp[17 + 2].toInt() and 0xFF) != 0
            saveHint = verRsp[17 + 3].toInt() and 0xFF
            hwDetectedRomBytes = when ((saveHint shr 4) and 0x0F) {
              1 -> 4L * 1024L * 1024L
              2 -> 8L * 1024L * 1024L
              3 -> 12L * 1024L * 1024L
              4 -> 16L * 1024L * 1024L
              5 -> 32L * 1024L * 1024L
              6 -> 64L * 1024L * 1024L
              else -> 0L
            }
            finalCrc = ByteBuffer.wrap(verRsp, 17 + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
          }

          cartIdentified = (finalState == 2)
          headerCrc32 = finalCrc
          if (!cartIdentified) {
            cartMediaCategory = "EMPTY"
            cartGameTitle = ""
            cartCodeAndRegion = ""
            cartCicLabel = ""
            cartHeaderChecksums = ""
            cartFlashChipSummary = ""
            cartOnChipSaveStatus = "No Cartridge"
            return@use "Auroxin reader online — cartridge slot is empty"
          }

          val probeRsp = UsbSessionManager.sendProbeFlash(fd, nextSeq())
          var probeCfi = cfiDetected
          var flashSummary = ""
          if (probeRsp != null && probeRsp.size >= 17 + 16) {
            probeCfi = (probeRsp[17 + 0].toInt() and 0xFF) != 0
            val id0 = probeRsp[17 + 1].toInt() and 0xFF
            val id1 = probeRsp[17 + 2].toInt() and 0xFF
            val id2 = probeRsp[17 + 3].toInt() and 0xFF
            val capBytes = ByteBuffer.wrap(probeRsp, 17 + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            val blkBytes = ByteBuffer.wrap(probeRsp, 17 + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            if (probeCfi || capBytes > 0L) {
              val capMb = capBytes / (1024L * 1024L)
              val blkKb = blkBytes / 1024L
              val idHex = "%02X:%02X:%02X".format(Locale.US, id0, id1, id2)
              flashSummary = "CFI $idHex · ${capMb}MB (Blk ${blkKb}KB)"
            }
          }

          cartMediaCategory = if (probeCfi || !isOrigMaskRom) "WRITABLE" else "ORIGINAL"
          cartFlashChipSummary = flashSummary

          val romBuf = ByteArray(4096)
          var romOff = 0
          var romOk = true
          while (romOff < 4096) {
            val chunk = minOf(224, 4096 - romOff)
            val r = UsbSessionManager.sendReadRange(fd, nextSeq(), region = 0, offset = romOff, length = chunk)
            if (r == null || r.size < 17 + chunk || (r[16].toInt() and 0xFF) != 0) {
              romOk = false
              break
            }
            System.arraycopy(r, 17, romBuf, romOff, chunk)
            romOff += chunk
          }

          var dbLookup: CartLookupResult? = null
          if (romOff >= 0x40) {
            val dbRes = N64CartDatabase.lookup(this@MainActivity, romBuf)
            dbLookup = dbRes
            val beHdr = toBigEndianPrefix(romBuf, 0x40)
            if (beHdr != null) {
              val rawTitle = String(beHdr, 0x20, 20, Charsets.ISO_8859_1).trim()
              val safeRawCode = String(beHdr, 0x3B, 4, Charsets.ISO_8859_1).filter { it.code in 0x21..0x7E }
              val cleanCode = dbRes?.code4?.ifEmpty { safeRawCode } ?: safeRawCode
              val reg = decodeN64Region(romBuf) ?: "UNK"
              cartCodeAndRegion = "${if (cleanCode.isNotEmpty()) cleanCode else "----"} · $reg"
              val dbMatched = dbRes != null && dbRes.matchSource in setOf("CRC1/CRC2", "CODE4+VER", "CODE4", "PREFIX3")
              val builtIn = resolveCanonicalGameTitle(cleanCode, rawTitle, reg)
              val (resolvedTitle, matchTag) = when {
                dbMatched -> dbRes!!.displayTitle to dbRes.matchSource
                dbRes?.matchSource == "HEADER_SJIS" -> dbRes.displayTitle to "HEADER_SJIS"
                !builtIn.startsWith("Unknown N64 Game") -> builtIn to "BUILTIN"
                else -> (dbRes?.displayTitle ?: builtIn) to (dbRes?.matchSource ?: "FALLBACK")
              }
              cartGameTitle = resolvedTitle
              cartCicLabel = if (romOk) (detectCicFromBootcode(romBuf) ?: "CIC-UNK") else "CIC-PARTIAL (${romOff}B)"
              cartHeaderChecksums = formatHeaderChecksums(romBuf) ?: ""
              val logLine = "ID [$matchTag] code=$cleanCode crc=${dbRes?.crcPair ?: "?"} read=${romOff}B -> $cartGameTitle"
              runOnUiThread { appendLog(logLine) }
            } else {
              val w0Hex = (0 until 4).joinToString("") { "%02X".format(romBuf[it].toInt() and 0xFF) }
              cartCodeAndRegion = "HDR-ERR"
              cartGameTitle = "Unrecognized Header Format"
              cartCicLabel = "CIC-UNK"
              cartHeaderChecksums = ""
              val logLine = "Header format unrecognized (read ${romOff}B, first4=0x$w0Hex)"
              runOnUiThread { appendLog(logLine) }
            }
          } else {
            cartCodeAndRegion = "READ-ERR"
            cartGameTitle = "Header Read Failed (${romOff}B)"
            cartCicLabel = "CIC-UNK"
            cartHeaderChecksums = ""
            val logLine = "Header read short: got ${romOff}B of 4096B"
            runOnUiThread { appendLog(logLine) }
          }

          val code4 = cartCodeAndRegion.substringBefore(" ·").trim()
          val baseProfile = resolveCartProfile(code4, saveHint, hwDetectedRomBytes)
          val dbSaveSpec = when (dbLookup?.saveTypeCode) {
            1 -> SaveSpec(region = 2, bytes = 512L, ext = "eep", label = "EEPROM 4K")
            2 -> SaveSpec(region = 2, bytes = 2048L, ext = "eep", label = "EEPROM 16K")
            3 -> SaveSpec(region = 1, bytes = 32L * 1024L, ext = "sra", label = "SRAM 32KB")
            4 -> SaveSpec(region = 3, bytes = 128L * 1024L, ext = "fla", label = "FlashRAM 128KB")
            5 -> SaveSpec(region = 1, bytes = 0L, ext = "sra", label = "No On-Cart Save (Ctrl Pak)")
            else -> null
          }
          val profile = CartProfile(
            romBytes = when {
              (dbLookup?.romBytes ?: 0L) > 0L && dbLookup?.matchSource == "CRC1/CRC2" -> dbLookup!!.romBytes
              hwDetectedRomBytes > 0L -> hwDetectedRomBytes
              (dbLookup?.romBytes ?: 0L) > 0L -> dbLookup!!.romBytes
              else -> baseProfile.romBytes
            },
            saveSpec = when {
              dbLookup?.matchSource == "CRC1/CRC2" && dbSaveSpec != null && saveHint == 3 && dbLookup?.saveTypeCode != 3 -> dbSaveSpec
              saveHint in 1..4 -> baseProfile.saveSpec
              dbSaveSpec != null -> dbSaveSpec
              else -> baseProfile.saveSpec
            }
          )
          detectedSaveSpec = profile.saveSpec
          if (profile.romBytes > 0L) {
            selectedRomBytes = profile.romBytes
          }
          val spinnerIdx = romSizeOptions.indexOfFirst { it.bytes == profile.romBytes }
          if (spinnerIdx >= 0) {
            runOnUiThread {
              if (spinnerRomSize.selectedItemPosition != spinnerIdx) {
                spinnerRomSize.setSelection(spinnerIdx)
              }
            }
          }

          val sampleBytes = minOf(512, profile.saveSpec.bytes.toInt())
          val saveSample = ByteArray(sampleBytes)
          var saveOff = 0
          var saveReadOk = true
          while (saveOff < sampleBytes) {
            val chunk = minOf(224, sampleBytes - saveOff)
            val s = UsbSessionManager.sendReadRange(
              fd = fd,
              seq = nextSeq(),
              region = profile.saveSpec.region,
              offset = saveOff,
              length = chunk
            )
            if (s == null || s.size < 17 + chunk || (s[16].toInt() and 0xFF) != 0) {
              saveReadOk = false
              break
            }
            System.arraycopy(s, 17, saveSample, saveOff, chunk)
            saveOff += chunk
          }

          val saveTypeLabel = profile.saveSpec.label
          cartOnChipSaveStatus = if (!saveReadOk) {
            "$saveTypeLabel (No Response)"
          } else {
            val allFF = saveSample.all { (it.toInt() and 0xFF) == 0xFF }
            val all00 = saveSample.all { it.toInt() == 0 }
            if (allFF || all00) {
              "$saveTypeLabel · Blank"
            } else {
              val hash6 = WriteGuardManager.sha256Hex(saveSample).take(6)
              "$saveTypeLabel · Active ($hash6)"
            }
          }

          val kindLabel = if (cartMediaCategory == "WRITABLE") "Writable Flash Repro" else "Original Mask ROM"
          val titleLabel = if (cartGameTitle.isNotEmpty()) "$cartGameTitle ($cartCodeAndRegion)" else "CRC 0x${Integer.toHexString(finalCrc).uppercase(Locale.US)}"
          "Inspected: $titleLabel [$kindLabel | $cartOnChipSaveStatus]"
        }
      }

      refreshSaveHistorySummary()
      lastActionText = summary
      appendLog(lastActionText)
      updateBadgesAndTelemetry()
    }
  }

  private fun updateBadgesAndTelemetry() {
    val earlyNodes = UsbSessionManager.findCandidateDevices(this)
    val earlyBootselCount = earlyNodes.count { it.isRp2040Bootloader }
    val earlyVendorCount = earlyNodes.count { !it.isRp2040Bootloader }
    if (earlyVendorCount > 0) {
      badgeUsbStatus.text = "USB: CFW CONNECTED"
      badgeUsbStatus.setTextColor(getColor(R.color.status_ok_fg))
      badgeUsbStatus.setBackgroundResource(R.drawable.bg_pill_ok)
    } else if (earlyBootselCount > 0) {
      badgeUsbStatus.text = "USB: BOOTSEL"
      badgeUsbStatus.setTextColor(getColor(R.color.status_warn_fg))
      badgeUsbStatus.setBackgroundResource(R.drawable.bg_pill_warn)
    } else {
      badgeUsbStatus.text = "USB: NO READER"
      badgeUsbStatus.setTextColor(getColor(R.color.status_warn_fg))
      badgeUsbStatus.setBackgroundResource(R.drawable.bg_pill_warn)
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

    val nodes = UsbSessionManager.findCandidateDevices(this)
    val bootselCount = nodes.count { it.isRp2040Bootloader }
    val vendorCount = nodes.count { !it.isRp2040Bootloader }
    val customReady = Uf2AssetManager.hasAsset(this, Uf2AssetManager.CUSTOM_UF2_ASSET)
    val factoryReady = Uf2AssetManager.hasAsset(this, Uf2AssetManager.FACTORY_UF2_ASSET)
    val factoryStatus = if (factoryReady) {
      val f = Uf2AssetManager.getImportedFirmwareFile(this, Uf2AssetManager.FACTORY_UF2_ASSET)
      if (f.exists()) "IMPORTED (${f.length()}B)" else "BUNDLED"
    } else {
      "MISSING (factory_aurox.uf2)"
    }

    txtTileUsb.text = when {
      vendorCount > 0 -> "CFW Online ($vendorCount)"
      bootselCount > 0 -> "BOOTSEL ($bootselCount)"
      else -> "No Device"
    }

    txtTileCart.text = when {
      cartIdentified && cartCodeAndRegion.isNotEmpty() -> cartCodeAndRegion
      cartIdentified -> "CRC 0x${Integer.toHexString(headerCrc32).uppercase(Locale.US)}"
      vendorCount > 0 -> "Empty Slot"
      else -> "Not Audited"
    }

    txtTileFirmware.text = when {
      cartIdentified && cartCicLabel.isNotEmpty() -> "$cartCicLabel · ${cartCodeAndRegion.substringAfter("· ", "N64")}"
      cartIdentified -> "CIC-6102 · N64"
      else -> "Awaiting Cart"
    }

    txtTileBackup.text = when {
      cartIdentified -> cartOnChipSaveStatus.substringBefore(" (")
      lastVerifiedDumpName != "NONE" -> lastVerifiedDumpName
      else -> "Not Scanned"
    }

    txtLastAction.text = lastActionText
    txtOutputFolder.text = "Output Dir: ${UsbSessionManager.describeOutputDestination(this)}"

    when {
      vendorCount == 0 && bootselCount == 0 -> {
        badgeCartSlot.text = "SLOT: NO READER"
        badgeCartSlot.setTextColor(getColor(R.color.status_warn_fg))
        badgeCartSlot.setBackgroundResource(R.drawable.bg_pill_warn)

        badgeCartType.text = "MEDIA: UNAUDITED"
        badgeCartType.setTextColor(getColor(R.color.text_secondary))
        badgeCartType.setBackgroundResource(R.drawable.bg_stat_tile)
      }
      bootselCount > 0 && vendorCount == 0 -> {
        badgeCartSlot.text = "SLOT: BOOTSEL MODE"
        badgeCartSlot.setTextColor(getColor(R.color.status_warn_fg))
        badgeCartSlot.setBackgroundResource(R.drawable.bg_pill_warn)

        badgeCartType.text = "REMOVE CART TO FLASH"
        badgeCartType.setTextColor(getColor(R.color.status_warn_fg))
        badgeCartType.setBackgroundResource(R.drawable.bg_pill_warn)
      }
      !cartIdentified -> {
        badgeCartSlot.text = "SLOT: EMPTY (NO CART)"
        badgeCartSlot.setTextColor(getColor(R.color.status_warn_fg))
        badgeCartSlot.setBackgroundResource(R.drawable.bg_pill_warn)

        badgeCartType.text = "MEDIA: INSERT N64 PAK"
        badgeCartType.setTextColor(getColor(R.color.text_secondary))
        badgeCartType.setBackgroundResource(R.drawable.bg_stat_tile)
      }
      cartMediaCategory == "WRITABLE" -> {
        badgeCartSlot.text = "SLOT: CART INSERTED"
        badgeCartSlot.setTextColor(getColor(R.color.status_ok_fg))
        badgeCartSlot.setBackgroundResource(R.drawable.bg_pill_ok)

        badgeCartType.text = "WRITABLE FLASH REPRO"
        badgeCartType.setTextColor(getColor(R.color.status_warn_fg))
        badgeCartType.setBackgroundResource(R.drawable.bg_pill_warn)
      }
      else -> {
        badgeCartSlot.text = "SLOT: CART INSERTED"
        badgeCartSlot.setTextColor(getColor(R.color.status_ok_fg))
        badgeCartSlot.setBackgroundResource(R.drawable.bg_pill_ok)

        badgeCartType.text = "ORIGINAL MASK ROM (RO)"
        badgeCartType.setTextColor(getColor(R.color.status_ok_fg))
        badgeCartType.setBackgroundResource(R.drawable.bg_pill_ok)
      }
    }

    val detailLines = mutableListOf<String>()
    if (cartIdentified) {
      val titleStr = if (cartGameTitle.isNotEmpty()) "$cartGameTitle [$cartCodeAndRegion]" else "Header CRC 0x${Integer.toHexString(headerCrc32).uppercase(Locale.US)}"
      val typeStr = if (cartMediaCategory == "WRITABLE") {
        "Writable Flash Repro ${if (cartFlashChipSummary.isNotEmpty()) "($cartFlashChipSummary)" else ""}"
      } else {
        "Original Nintendo Mask ROM (Read-Only)"
      }
      detailLines.add("Game    : $titleStr")
      detailLines.add("Media   : $typeStr")
      if (cartCicLabel.isNotEmpty() || cartHeaderChecksums.isNotEmpty()) {
        detailLines.add("Security: $cartCicLabel  $cartHeaderChecksums")
      }
      detailLines.add("On-Cart : $cartOnChipSaveStatus")
    } else if (vendorCount > 0) {
      detailLines.add("Reader  : Auroxin v2.1 CFW connected — no N64 Game Pak detected in slot.")
    } else {
      detailLines.add("Reader  : Connect Auroxin v2.1 via USB OTG to inspect cartridge & saves.")
    }

    if (cartSaveHistoryLines.isNotEmpty()) {
      detailLines.add("Saved Backups (Timestamped):")
      cartSaveHistoryLines.forEach { line -> detailLines.add(" • $line") }
    } else {
      detailLines.add("Saved Backups: None exported yet.")
    }
    txtCartDetailsBody.text = detailLines.joinToString("\n")

    when {
      weArmed -> {
        imgCartHero.alpha = 1.0f
        txtCartHeroTitle.text = "${cartGameTitle.ifEmpty { "N64 Game Pak" }} · /WE ARMED"
        txtCartHeroSubtitle.text = "GPIO 18 write enable active. Flash ROM or save now, then tap Lock /WE Safe."
        txtNextStepHint.text = "Next: Tap Flash Cart or Flash Save, then immediately Lock /WE Safe."
      }
      cartIdentified -> {
        imgCartHero.alpha = 1.0f
        val kindShort = if (cartMediaCategory == "WRITABLE") "Writable Flash Repro" else "Original Mask ROM"
        txtCartHeroTitle.text = cartGameTitle.ifEmpty { "N64 Game Pak Verified" }
        txtCartHeroSubtitle.text = "$kindShort · ${cartCodeAndRegion.ifEmpty { "CRC 0x${Integer.toHexString(headerCrc32).uppercase(Locale.US)}" }} · $cartOnChipSaveStatus"
        txtNextStepHint.text = when {
          verifiedBackup == null -> "Next: Select ROM Size below and tap Dump ROM or Dump Save for a SHA-256 backup."
          cartMediaCategory == "WRITABLE" -> "Backup verified ($lastVerifiedDumpName). Ready for more dumps or Step 1 write unlock."
          else -> "Original Mask ROM (read-only). Backup verified ($lastVerifiedDumpName) — safe to dump ROM or Save."
        }
      }
      vendorCount > 0 -> {
        imgCartHero.alpha = 0.50f
        txtCartHeroTitle.text = "Auroxin Reader Online · Empty Slot"
        txtCartHeroSubtitle.text = "No N64 cartridge detected in the slot. Insert a Game Pak firmly and tap Refresh & Scan."
        txtNextStepHint.text = "Next: Seat an N64 Game Pak into the Auroxin slot, then tap Refresh & Scan."
      }
      bootselCount > 0 -> {
        imgCartHero.alpha = 0.65f
        txtCartHeroTitle.text = "RP2040 BOOTSEL Mode Detected"
        txtCartHeroSubtitle.text = "Ensure no N64 cartridge is inserted, then open Firmware to flash CFW or Restore Factory."
        txtNextStepHint.text = "Next: Tap Firmware at top-right → Flash CFW (with no cartridge inserted)."
      }
      else -> {
        imgCartHero.alpha = 0.45f
        txtCartHeroTitle.text = "Awaiting Auroxin Reader"
        txtCartHeroSubtitle.text = "Connect Auroxin v2.1 via USB OTG to detect cartridge, media type & saves."
        txtNextStepHint.text = "Next: Connect the Auroxin Pico reader via USB OTG and tap Refresh & Scan."
      }
    }

    txtNextStepHint.text = "${txtNextStepHint.text}\nStatus: $lastActionText"

    val hasReader = vendorCount > 0
    val canReadCart = hasReader && cartIdentified
    val isWritableCart = canReadCart && cartMediaCategory != "ORIGINAL"
    fun setActionReady(viewId: Int, ready: Boolean) {
      findViewById<View>(viewId)?.apply {
        isEnabled = ready
        alpha = if (ready) 1.0f else 0.45f
      }
    }
    setActionReady(R.id.btnQueryInfo, hasReader)
    setActionReady(R.id.btnVerifyCart, hasReader)
    setActionReady(R.id.btnDumpHeader, canReadCart)
    setActionReady(R.id.btnProbeFlash, hasReader)
    setActionReady(R.id.btnDumpSave, canReadCart && detectedSaveSpec.bytes > 0L)
    setActionReady(R.id.btnDumpBoth, canReadCart)
    setActionReady(R.id.btnStageBackupAndConfirm, isWritableCart)
    setActionReady(R.id.btnArmWrite, isWritableCart && twoStepConfirmed)
    setActionReady(R.id.btnDisarmWrite, weArmed)
    setActionReady(R.id.btnFlashCartridge, isWritableCart && weArmed && selectedRomBytesData != null)
    setActionReady(R.id.btnFlashSave, canReadCart && weArmed && selectedSaveBytesData != null)
  }
  private fun appendLog(line: String) {
    if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
      runOnUiThread { appendLog(line) }
      return
    }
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

  private fun resolveCartProfile(gameCode4: String, fwSaveHint: Int, hwDetectedRomBytes: Long = 0L): CartProfile {
    val eep4k = SaveSpec(region = 2, bytes = 512L, ext = "eep", label = "EEPROM 4K")
    val eep16k = SaveSpec(region = 2, bytes = 2048L, ext = "eep", label = "EEPROM 16K")
    val sram32k = SaveSpec(region = 1, bytes = 32L * 1024L, ext = "sra", label = "SRAM 32KB")
    val flash1m = SaveSpec(region = 3, bytes = 128L * 1024L, ext = "fla", label = "FlashRAM 128KB")
    val noCartSave = SaveSpec(region = 1, bytes = 0L, ext = "sra", label = "No On-Cart Save (Ctrl Pak)")

    val prefix3 = if (gameCode4.length >= 3) gameCode4.substring(0, 3).uppercase(Locale.US) else ""
    val known = when (prefix3) {
      "NSM" -> CartProfile(8L * 1024L * 1024L, eep4k)
      "NKT" -> CartProfile(12L * 1024L * 1024L, eep4k)
      "NFX" -> CartProfile(12L * 1024L * 1024L, eep4k)
      "NWR" -> CartProfile(8L * 1024L * 1024L, eep4k)
      "NPW" -> CartProfile(8L * 1024L * 1024L, eep4k)
      "NGE" -> CartProfile(12L * 1024L * 1024L, eep4k)
      "NBK" -> CartProfile(16L * 1024L * 1024L, eep4k)
      "NDY" -> CartProfile(12L * 1024L * 1024L, eep4k)
      "NDO" -> CartProfile(32L * 1024L * 1024L, eep16k)
      "NB7" -> CartProfile(32L * 1024L * 1024L, eep16k)
      "NPD" -> CartProfile(32L * 1024L * 1024L, eep16k)
      "NCF" -> CartProfile(64L * 1024L * 1024L, eep16k)
      "NYS" -> CartProfile(16L * 1024L * 1024L, eep16k)
      "NM8" -> CartProfile(32L * 1024L * 1024L, eep16k)
      "NMV" -> CartProfile(32L * 1024L * 1024L, eep4k)
      "NRI" -> CartProfile(12L * 1024L * 1024L, sram32k)
      "CZL" -> CartProfile(32L * 1024L * 1024L, sram32k)
      "NAL" -> CartProfile(16L * 1024L * 1024L, sram32k)
      "NFZ" -> CartProfile(16L * 1024L * 1024L, sram32k)
      "NMF" -> CartProfile(16L * 1024L * 1024L, sram32k)
      "NOB" -> CartProfile(32L * 1024L * 1024L, sram32k)
      "NRE" -> CartProfile(64L * 1024L * 1024L, sram32k)
      "NZS" -> CartProfile(32L * 1024L * 1024L, flash1m)
      "NMQ" -> CartProfile(64L * 1024L * 1024L, flash1m)
      "NP3" -> CartProfile(64L * 1024L * 1024L, flash1m)
      "NPO" -> CartProfile(32L * 1024L * 1024L, flash1m)
      "NPF" -> CartProfile(16L * 1024L * 1024L, flash1m)
      "NK4" -> CartProfile(32L * 1024L * 1024L, flash1m)
      "NJD" -> CartProfile(32L * 1024L * 1024L, flash1m)
      else -> null
    }

    val hwSave = when (fwSaveHint) {
      1 -> eep4k
      2 -> eep16k
      3 -> sram32k
      4 -> flash1m
      else -> null
    }
    val resolvedSave = hwSave ?: known?.saveSpec ?: noCartSave
    val resolvedRom = if (hwDetectedRomBytes > 0L) {
      hwDetectedRomBytes
    } else {
      known?.romBytes ?: (16L * 1024L * 1024L)
    }
    return CartProfile(romBytes = resolvedRom, saveSpec = resolvedSave)
  }

  private fun setupMainTabs() {
    val viewPager = findViewById<ViewPager2>(R.id.viewPagerMain)
    val tabLayout = findViewById<TabLayout>(R.id.tabLayoutMain)
    val stagingPool = findViewById<android.widget.FrameLayout>(R.id.tabPageStagingPool)
    val backupsScroll = androidx.core.widget.NestedScrollView(this).apply {
      id = View.generateViewId()
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
      )
      isFillViewport = true
    }
    val backupsContent = android.widget.LinearLayout(this).apply {
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      )
      orientation = android.widget.LinearLayout.VERTICAL
    }
    backupsScroll.addView(backupsContent)

    val pages = listOf<View>(
      findViewById(R.id.tabPageInspector),
      findViewById(R.id.tabPageBackupWrite),
      backupsScroll,
      findViewById(R.id.tabPageFirmware),
      findViewById(R.id.tabPageLog),
    )
    (stagingPool.parent as? ViewGroup)?.removeView(stagingPool)
    val titles = listOf("Inspector", "Backup & Write", "Backups & Tools", "Firmware", "Log")
    viewPager.offscreenPageLimit = pages.size

    pages.forEach { page ->
      (page.parent as? ViewGroup)?.removeView(page)
      page.visibility = View.VISIBLE
    }

    viewPager.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
      override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val wrapper = android.widget.FrameLayout(parent.context).apply {
          layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
          )
        }
        return object : RecyclerView.ViewHolder(wrapper) {}
      }

      override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (position == 2) {
          populateBackupsAndConversionsTab(backupsContent) {
            viewPager.currentItem = 1
          }
        }
        val container = holder.itemView as android.widget.FrameLayout
        val page = pages[position]
        if (page.parent === container) return
        (page.parent as? ViewGroup)?.removeView(page)
        container.removeAllViews()
        container.addView(
          page,
          android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
          ),
        )
      }

      override fun getItemCount(): Int = pages.size
    }

    TabLayoutMediator(tabLayout, viewPager) { tab, position ->
      tab.text = titles[position]
    }.attach()

    findViewById<MaterialButton>(R.id.btnToggleGuide)?.setOnClickListener {
      viewPager.currentItem = 3
    }
    findViewById<MaterialButton>(R.id.btnToggleSettings)?.setOnClickListener {
      viewPager.currentItem = 3
    }
  }

  private fun resolveCanonicalGameTitle(gameCode4: String, rawHeaderTitle: String, regionLabel: String): String {
    val prefix3 = if (gameCode4.length >= 3) gameCode4.substring(0, 3).uppercase(Locale.US) else ""
    val regChar = if (gameCode4.length >= 4) gameCode4[3].uppercaseChar() else ' '
    val regionTag = when (regChar) {
      'E' -> "USA"
      'J' -> "Japan"
      'P' -> "Europe"
      'D' -> "Germany"
      'F' -> "France"
      'I' -> "Italy"
      'S' -> "Spain"
      'U' -> "Australia"
      else -> when (regionLabel) {
        "NTSC-U" -> "USA"
        "NTSC-J" -> "Japan"
        "PAL" -> "Europe"
        else -> ""
      }
    }
    val baseTitle = when (prefix3) {
      "NRI" -> "The New Tetris"
      "NSM" -> "Super Mario 64"
      "NKT" -> "Mario Kart 64"
      "NFX" -> "Star Fox 64"
      "NWR" -> "Wave Race 64"
      "NPW" -> "Pilotwings 64"
      "NGE" -> "GoldenEye 007"
      "NBK" -> "Banjo-Kazooie"
      "NB7" -> "Banjo-Tooie"
      "NDY" -> "Diddy Kong Racing"
      "NDO" -> "Donkey Kong 64"
      "NPD" -> "Perfect Dark"
      "NCF" -> "Conker's Bad Fur Day"
      "NYS" -> "Yoshi's Story"
      "NM8" -> "Mario Tennis"
      "NMP" -> "Mario Party"
      "NMW" -> "Mario Party 2"
      "NMV" -> "Mario Party 3"
      "CZL" -> "The Legend of Zelda - Ocarina of Time"
      "NZS" -> "The Legend of Zelda - Majora's Mask"
      "NAL" -> "Super Smash Bros."
      "NFZ" -> "F-Zero X"
      "NMF" -> "Mario Golf"
      "NOB" -> "Ogre Battle 64 - Person of Lordly Caliber"
      "NRE" -> "Resident Evil 2"
      "NMQ" -> "Paper Mario"
      "NP3" -> "Pokemon Stadium 2"
      "NPO" -> "Pokemon Stadium"
      "NPF" -> "Pokemon Snap"
      "NK4" -> "Kirby 64 - The Crystal Shards"
      "NJD" -> "Jet Force Gemini"
      "NTE" -> "1080 Snowboarding"
      "NWO" -> "WWF No Mercy"
      else -> {
        val cleaned = rawHeaderTitle.replace(Regex("""[^A-Za-z0-9 '&\-:.!]"""), " ")
          .replace(Regex("""\s+"""), " ")
          .trim()
        if (cleaned.isEmpty()) {
          if (gameCode4.isNotBlank()) "Unknown N64 Game [$gameCode4]" else "Unknown N64 Game"
        } else {
          cleaned.lowercase(Locale.US).split(" ").joinToString(" ") { word ->
            word.replaceFirstChar { ch -> ch.titlecase(Locale.US) }
          }
        }
      }
    }
    return if (regionTag.isNotEmpty()) "$baseTitle ($regionTag)" else baseTitle
  }

  private fun buildEmulatorBaseName(): String? {
    if (!cartIdentified || cartGameTitle.isBlank()) return null
    val sanitized = cartGameTitle
      .replace(Regex("[\\/:*?\"<>|]"), " -")
      .replace(Regex("""\s+"""), " ")
      .trim()
    return sanitized.ifEmpty { null }
  }
}
