package com.auroxaddon.app

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Uf2AssetManager {
  const val CUSTOM_UF2_ASSET: String = "custom_dumper.uf2"
  const val FACTORY_UF2_ASSET: String = "factory_aurox.uf2"
  private const val UF2_MAGIC_START0: Int = 0x0A324655
  private const val UF2_MAGIC_START1: Int = 0x9E5D5157.toInt()
  private const val UF2_MAGIC_END: Int = 0x0AB16F30
  private const val RP2040_FAMILY_ID: Int = 0xE48BFF56.toInt()

  fun hasAsset(context: Context, assetName: String): Boolean {
    if (getImportedFirmwareFile(context, assetName).exists()) {
      return true
    }
    return try {
      context.assets.open(assetName).use { true }
    } catch (_: Throwable) {
      false
    }
  }

  fun isImportedOverridePresent(context: Context, assetName: String): Boolean {
    return getImportedFirmwareFile(context, assetName).exists()
  }

  fun getImportedFirmwareFile(context: Context, assetName: String): File {
    val dir = File(context.filesDir, "firmware_images")
    if (!dir.exists()) {
      dir.mkdirs()
    }
    return File(dir, assetName)
  }

  fun validateRp2040Uf2(bytes: ByteArray): Result<Int> {
    if (bytes.size < 512 || bytes.size % 512 != 0) {
      return Result.failure(IllegalArgumentException("Invalid UF2 size (${bytes.size} B; must be 512 B multiple)"))
    }
    val totalBlocks = bytes.size / 512
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until totalBlocks) {
      val base = i * 512
      val m0 = buf.getInt(base)
      val m1 = buf.getInt(base + 4)
      val payloadSize = buf.getInt(base + 16)
      val blockNo = buf.getInt(base + 20)
      val numBlocks = buf.getInt(base + 24)
      val fam = buf.getInt(base + 28)
      val endM = buf.getInt(base + 508)
      if (m0 != UF2_MAGIC_START0 || m1 != UF2_MAGIC_START1 || endM != UF2_MAGIC_END) {
        return Result.failure(IllegalArgumentException("Corrupt UF2 magic at block $i"))
      }
      if (payloadSize <= 0 || payloadSize > 476 || blockNo != i || numBlocks != totalBlocks) {
        return Result.failure(IllegalArgumentException("Invalid UF2 geometry at block $i"))
      }
      if (fam != RP2040_FAMILY_ID) {
        return Result.failure(IllegalArgumentException("Wrong UF2 family ID at block $i (expected RP2040)"))
      }
    }
    return Result.success(totalBlocks)
  }

  fun importUf2FromUri(context: Context, uri: Uri, targetAssetName: String): Result<Int> {
    return try {
      val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        ?: return Result.failure(IllegalStateException("Unable to open selected UF2 stream"))
      val valid = validateRp2040Uf2(bytes)
      if (valid.isFailure) {
        return valid
      }
      val dest = getImportedFirmwareFile(context, targetAssetName)
      dest.writeBytes(bytes)
      valid
    } catch (t: Throwable) {
      Result.failure(t)
    }
  }

  fun stageAssetToCache(context: Context, assetName: String): File? {
    val imported = getImportedFirmwareFile(context, assetName)
    if (imported.isFile() && imported.length() >= 512L) {
      return imported
    }
    return try {
      val outDir = File(context.cacheDir, "staged_uf2")
      if (!outDir.exists()) {
        outDir.mkdirs()
      }
      val outFile = File(outDir, assetName)
      context.assets.open(assetName).use { input ->
        outFile.outputStream().use { output ->
          input.copyTo(output)
        }
      }
      if (outFile.length() > 0L) outFile else null
    } catch (_: Throwable) {
      null
    }
  }
}
