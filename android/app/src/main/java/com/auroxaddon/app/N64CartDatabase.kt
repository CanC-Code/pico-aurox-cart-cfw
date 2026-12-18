package com.auroxaddon.app

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.Locale

data class CartDbEntry(
  val crcPair: String,
  val code4: String,
  val version: Int?,
  val title: String,
  val region: String,
  val romBytes: Long,
  val saveTypeCode: Int // 0=unknown, 1=EEP4K, 2=EEP16K, 3=SRAM32K, 4=FLASH1M, 5=NONE/CTRLPAK
)

data class CartLookupResult(
  val displayTitle: String,
  val matchSource: String,
  val crcPair: String,
  val code4: String,
  val version: Int,
  val regionTag: String,
  val mediaLabel: String,
  val romBytes: Long,
  val saveTypeCode: Int
)

object N64CartDatabase {
  private const val ASSET_NAME = "n64_cart_db.tsv"

  @Volatile private var loaded = false
  private val byCrcRegion = HashMap<String, CartDbEntry>()
  private val byCrc = HashMap<String, CartDbEntry>()
  private val byCodeVer = HashMap<String, CartDbEntry>()
  private val byCode4 = HashMap<String, CartDbEntry>()
  private val byPrefix3 = HashMap<String, CartDbEntry>()
  private val ambiguousPrefix3 = HashSet<String>()

  private val cleanUnicodeTitleRegex = Regex("""[^\p{L}\p{N} '&\-:.!+/]""")
  private val multiSpaceRegex = Regex("""\s+""")

  @Synchronized
  fun ensureLoaded(context: Context) {
    if (loaded) return
    loaded = true
    try {
      context.assets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).useLines { lines ->
        for (rawLine in lines) {
          val line = rawLine.trim()
          if (line.isEmpty() || line.startsWith("#")) continue
          val cols = line.split('\t')
          if (cols.size < 4) continue
          val crc = cols[0].trim().uppercase(Locale.US)
          if (crc == "CRC1:CRC2") continue

          val code4 = cols[1].trim().uppercase(Locale.US)
          val ver = cols[2].trim().toIntOrNull()
          val title = cols[3].trim()
          if (title.isEmpty()) continue
          val region = cols.getOrNull(4)?.trim().orEmpty()
          val romMb = cols.getOrNull(5)?.trim()?.toLongOrNull() ?: 0L
          val romBytes = if (romMb > 0L) romMb * 1024L * 1024L else 0L
          val saveCode = parseSaveCode(cols.getOrNull(6)?.trim().orEmpty())

          val entry = CartDbEntry(crc, code4, ver, title, region, romBytes, saveCode)
          if (crc.isNotEmpty() && crc != "00000000:00000000") {
            if (region.isNotBlank()) {
              byCrcRegion.putIfAbsent("$crc|${region.uppercase(Locale.US)}", entry)
            }
            byCrc.putIfAbsent(crc, entry)
          }
          if (code4.length == 4) {
            if (ver != null) {
              byCodeVer.putIfAbsent("$code4:$ver", entry)
            }
            byCode4.putIfAbsent(code4, entry)
            val p3 = code4.substring(0, 3)
            val existing = byPrefix3[p3]
            if (existing == null) {
              byPrefix3[p3] = entry
            } else if (!existing.title.equals(entry.title, ignoreCase = true)) {
              ambiguousPrefix3.add(p3)
            }
          }
        }
      }
      for (p3 in ambiguousPrefix3) {
        byPrefix3.remove(p3)
      }
    } catch (_: Throwable) {
      // Asset not bundled yet; fallback decoding still runs safely.
    }
  }

  private fun parseSaveCode(raw: String): Int = when (raw.uppercase(Locale.US)) {
    "1", "EEP4K", "EEPROM4K", "EEPROM 4KB" -> 1
    "2", "EEP16K", "EEPROM16K", "EEPROM 16KB" -> 2
    "3", "SRAM", "SRAM32K", "SRAM 32KB" -> 3
    "4", "FLASH", "FLASHRAM", "FLASH1M", "FLASH RAM" -> 4
    "5", "NONE", "CTRLPAK", "CONTROLLER PAK", "MEMPAK" -> 5
    else -> 0
  }

  fun toBigEndianHeader64(bytes: ByteArray): ByteArray? {
    if (bytes.size < 0x40) return null
    val magic = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
    return when (magic) {
      0x80371240.toInt() -> bytes.copyOf(0x40)
      0x37804012 -> ByteArray(0x40).also { out ->
        var i = 0
        while (i + 1 < 0x40) {
          out[i] = bytes[i + 1]
          out[i + 1] = bytes[i]
          i += 2
        }
      }
      0x40123780 -> ByteArray(0x40).also { out ->
        var i = 0
        while (i + 3 < 0x40) {
          out[i] = bytes[i + 3]
          out[i + 1] = bytes[i + 2]
          out[i + 2] = bytes[i + 1]
          out[i + 3] = bytes[i]
          i += 4
        }
      }
      else -> null
    }
  }

  fun lookup(context: Context, romBytesInput: ByteArray): CartLookupResult? {
    ensureLoaded(context)
    val hdr = toBigEndianHeader64(romBytesInput) ?: return null

    val crc1 = ByteBuffer.wrap(hdr, 0x10, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
    val crc2 = ByteBuffer.wrap(hdr, 0x14, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
    val crcPair = String.format(Locale.US, "%08X:%08X", crc1, crc2)

    val mediaByte = (hdr[0x3B].toInt() and 0xFF).toChar()
    val mediaLabel = when (mediaByte) {
      'N' -> "Game Pak"
      'D' -> "64DD"
      'C' -> "Expandable Cart"
      'E' -> "64DD Expansion"
      'Z' -> "Aleck64"
      else -> "Media-0x${(hdr[0x3B].toInt() and 0xFF).toString(16).uppercase(Locale.US)}"
    }

    val code4Builder = StringBuilder(4)
    for (i in 0x3B..0x3E) {
      val b = hdr[i].toInt() and 0xFF
      if (b in 0x21..0x7E) code4Builder.append(b.toChar().uppercaseChar())
    }
    val code4 = code4Builder.toString()
    val regChar = if (hdr[0x3E].toInt() and 0xFF in 0x21..0x7E) {
      (hdr[0x3E].toInt() and 0xFF).toChar().uppercaseChar()
    } else ' '
    val version = hdr[0x3F].toInt() and 0xFF

    val headerRegion = regionTagFromByte(regChar)

    val crcRegKey = if (headerRegion.isNotBlank()) "$crcPair|${headerRegion.uppercase(Locale.US)}" else ""
    val (entry, source) = when {
      crcRegKey.isNotEmpty() && byCrcRegion.containsKey(crcRegKey) -> byCrcRegion[crcRegKey] to "CRC1/CRC2"
      byCrc.containsKey(crcPair) -> byCrc[crcPair] to "CRC1/CRC2"
      code4.length == 4 && byCodeVer.containsKey("$code4:$version") -> byCodeVer["$code4:$version"] to "CODE4+VER"
      code4.length == 4 && byCode4.containsKey(code4) -> byCode4[code4] to "CODE4"
      code4.length >= 3 && byPrefix3.containsKey(code4.substring(0, 3)) -> byPrefix3[code4.substring(0, 3)] to "PREFIX3"
      else -> null to ""
    }

    if (entry != null) {
      val reg = if (headerRegion.isNotBlank()) headerRegion else entry.region
      val revNum = entry.version ?: version
      val hasRev = entry.title.contains(Regex("""\((?:Rev|V1\.)\s*\d+\)""", RegexOption.IGNORE_CASE))
      val hasReg = reg.isNotBlank() && entry.title.contains(
        Regex("""\(${Regex.escape(reg)}\)(?:\s*\((?:Rev|V1\.)\s*\d+\))?$""", RegexOption.IGNORE_CASE)
      )
      val base = if (hasReg || reg.isBlank()) entry.title else "${entry.title} ($reg)"
      val displayTitle = if (revNum > 0 && !hasRev) "$base (Rev $revNum)" else base
      return CartLookupResult(
        displayTitle = displayTitle,
        matchSource = source,
        crcPair = crcPair,
        code4 = code4,
        version = version,
        regionTag = reg,
        mediaLabel = mediaLabel,
        romBytes = entry.romBytes,
        saveTypeCode = entry.saveTypeCode
      )
    }

    val (decodedHeader, headerSource) = decodeHeaderTitle(hdr, regChar)
    val displayTitle = if (decodedHeader.isNotEmpty()) {
      val base = if (headerRegion.isNotBlank()) "$decodedHeader ($headerRegion)" else decodedHeader
      if (version > 0) "$base (Rev $version)" else base
    } else {
      val idTag = if (code4.isNotEmpty()) "$code4 · $crcPair" else crcPair
      "Unknown N64 Game [$idTag]"
    }

    return CartLookupResult(
      displayTitle = displayTitle,
      matchSource = if (decodedHeader.isNotEmpty()) headerSource else "UNIDENTIFIED",
      crcPair = crcPair,
      code4 = code4,
      version = version,
      regionTag = headerRegion,
      mediaLabel = mediaLabel,
      romBytes = 0L,
      saveTypeCode = 0
    )
  }

  private fun decodeHeaderTitle(hdr: ByteArray, regChar: Char): Pair<String, String> {
    var start = 0x20
    var end = 0x34
    while (start < end && (hdr[start].toInt() and 0xFF) in setOf(0x00, 0x20)) start++
    while (end > start && (hdr[end - 1].toInt() and 0xFF) in setOf(0x00, 0x20)) end--
    if (start >= end) return "" to "UNIDENTIFIED"

    val slice = hdr.copyOfRange(start, end)
    val hasHighBytes = slice.any { (it.toInt() and 0x80) != 0 }
    return if (regChar == 'J' || hasHighBytes) {
      val sjis = try {
        String(slice, Charset.forName("Shift_JIS"))
      } catch (_: Throwable) {
        String(slice, Charsets.ISO_8859_1)
      }
      val cleaned = sjis.replace(cleanUnicodeTitleRegex, " ").replace(multiSpaceRegex, " ").trim()
      cleaned to "HEADER_SJIS"
    } else {
      val ascii = String(slice, Charsets.US_ASCII)
      val cleaned = ascii.replace(cleanUnicodeTitleRegex, " ").replace(multiSpaceRegex, " ").trim()
      val formatted = cleaned.lowercase(Locale.US).split(" ").joinToString(" ") { w ->
        w.replaceFirstChar { ch -> ch.titlecase(Locale.US) }
      }
      formatted to "HEADER_ASCII"
    }
  }

  private fun regionTagFromByte(regChar: Char): String = when (regChar) {
    'E' -> "USA"
    'J' -> "Japan"
    'P', 'X', 'Y', 'Z' -> "Europe"
    'D' -> "Germany"
    'F' -> "France"
    'I' -> "Italy"
    'S' -> "Spain"
    'U' -> "Australia"
    'A' -> "All-NTSC"
    'B' -> "Brazil"
    'C' -> "China"
    'H' -> "Netherlands"
    'K' -> "Korea"
    'N' -> "Canada"
    'W' -> "Scandinavia"
    'G' -> "Gateway 64 NTSC"
    'L' -> "Gateway 64 PAL"
    else -> ""
  }
}
