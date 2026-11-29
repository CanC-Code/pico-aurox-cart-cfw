package com.auroxaddon.app

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {
  private var bridgeService: IUsbBridgeService? = null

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
      updateUi()
    }

    override fun onServiceDisconnected(name: ComponentName?) {
      bridgeService = null
      updateUi()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)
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
      append("Connected USB nodes: ${usbDevices.size}")
    }
  }
}
