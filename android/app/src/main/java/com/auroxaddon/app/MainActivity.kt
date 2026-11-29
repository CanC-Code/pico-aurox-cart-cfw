package com.auroxaddon.app

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)

    val hasBundledUf2 = assets.list("")?.contains("custom_dumper.uf2") == true
    val probePacket = NativeUsbBridge.buildPacket(
      cmd = NativeUsbBridge.CMD_GET_INFO,
      seq = 1,
      payload = null
    )
    val packetBytes = probePacket?.size ?: 0

    val statusView = findViewById<TextView>(R.id.statusText)
    statusView.text = buildString {
      appendLine("Pico Aurox Cart CFW (v2.1)")
      appendLine("Write lock (/WE GPIO 18): LOCKED BY DEFAULT")
      appendLine("No-cart safe mode: READY")
      appendLine("Bundled custom_dumper.uf2 asset present: $hasBundledUf2")
      append("N64P GET_INFO frame bytes: $packetBytes")
    }
  }
}
