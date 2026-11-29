package com.auroxaddon.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream

object Uf2AssetManager {
  const val CUSTOM_UF2_ASSET = "custom_dumper.uf2"
  const val FACTORY_UF2_ASSET = "factory_aurox.uf2"

  fun hasAsset(context: Context, assetName: String): Boolean {
    return context.assets.list("")?.contains(assetName) == true
  }

  fun stageAssetToCache(context: Context, assetName: String): File? {
    if (!hasAsset(context, assetName)) {
      return null
    }
    val outDir = File(context.cacheDir, "uf2_staged").apply { mkdirs() }
    val outFile = File(outDir, assetName)
    context.assets.open(assetName).use { input ->
      FileOutputStream(outFile, false).use { output ->
        input.copyTo(output)
        output.flush()
      }
    }
    return outFile
  }
}
