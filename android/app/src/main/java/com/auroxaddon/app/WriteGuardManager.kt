package com.auroxaddon.app

import android.content.Context
import java.io.File
import java.security.MessageDigest

data class BackupRecord(
  val backupFile: File,
  val sha256Hex: String,
  val byteCount: Long
)

object WriteGuardManager {
  const val ARM_MAGIC: Int = 0x4E363457 // "N64W"
  const val CMD_ARM_WRITE: Int = 0x10
  const val CMD_DISARM_WRITE: Int = 0x11
  const val DEFAULT_TIMEOUT_MS: Int = 5000

  fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
  }

  fun writeVerifiedBackup(
    context: Context,
    label: String,
    data: ByteArray
  ): BackupRecord? {
    if (data.isEmpty()) {
      return null
    }
    val dir = File(context.filesDir, "backups")
    if (!dir.exists() && !dir.mkdirs()) {
      return null
    }
    val safeLabel = label.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val target = File(dir, "$safeLabel.bin")
    target.writeBytes(data)
    val expectedHash = sha256Hex(data)
    val readBackHash = sha256Hex(target.readBytes())
    if (expectedHash != readBackHash) {
      target.delete()
      return null
    }
    return BackupRecord(
      backupFile = target,
      sha256Hex = readBackHash,
      byteCount = target.length()
    )
  }

  fun canArmWrite(
    twoStepConfirmed: Boolean,
    verifiedBackup: BackupRecord?,
    cartIdentified: Boolean,
    cartHeaderCrc: Int
  ): Boolean {
    return twoStepConfirmed &&
      verifiedBackup != null &&
      verifiedBackup.backupFile.exists() &&
      cartIdentified &&
      cartHeaderCrc != 0
  }
}
