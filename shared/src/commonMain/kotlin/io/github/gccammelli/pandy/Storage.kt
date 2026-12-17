package io.github.gccammelli.pandy

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/*
 * The printer's own storage (SD card or internal), over FTPS on port 990 in direct mode: print files (.3mf) in its
 * root and /cache, timelapses in /timelapse. 3MF files are zips; [zipEntry] reads one file out of one by fetching only
 * the bytes it needs, so a thumbnail costs kilobytes instead of the whole print file.
 */

/** [modified] is "YYYY-MM-DDTHH:MM" (the printer's local time; the year is guessed for recent files, as `ls` omits it). */
data class FileEntry(val name: String, val size: Long, val modified: String, val dir: Boolean)

class PrinterStorageException(val code: Int, detail: String) : Exception("Printer storage: $code ${detail.trim()}") {
    val detail: String = detail.trim()
}

interface PrinterStorage {
    suspend fun list(dir: String): List<FileEntry>
    /** [length] -1 reads to the end. */
    suspend fun read(path: String, offset: Long = 0, length: Int = -1): ByteArray
    suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit = {})
    /** Creates one folder on the printer's storage (FTP `MKD`). */
    suspend fun mkdir(dir: String): Unit = throw UnsupportedOperationException("This storage can't create folders")
    /** Deletes one file (not a folder). */
    suspend fun delete(path: String): Unit = throw ApiException("This storage can't delete files")
}

internal val UPLOAD_ROOTS = listOf("/cache", "/", "/sdcard", "/usb")

/** Remembers which upload root worked for each printer serial during this app session. */
internal object UploadRootCache {
    private val roots = MutableStateFlow<Map<String, String>>(emptyMap())
    fun get(serial: String): String? = serial.takeIf { it.isNotBlank() }?.let { roots.value[it] }
    fun set(serial: String, root: String) {
        if (serial.isNotBlank()) roots.update { it + (serial to root) }
    }
    fun clear(serial: String) {
        if (serial.isNotBlank()) roots.update { it - serial }
    }
    fun clearAll() { roots.value = emptyMap() }
}

internal fun uploadRemotePath(root: String, name: String): String =
    if (root == "/") "/$name" else "${root.trimEnd('/')}/$name"

/** Formats a landed upload location for `print_project_file` (matches legacy `"cache/<name>"` when `/cache` works). */
internal fun uploadPrintPath(root: String, name: String): String = when (root) {
    "/cache" -> "cache/$name"
    "/" -> name
    "/sdcard" -> "file:///sdcard/$name"
    "/usb" -> "file:///usb/$name"
    "/usb/cache" -> "file:///usb/cache/$name"
    else -> "${root.trim('/')}/$name"
}

/** Builds the MQTT `project_file` `url` field for a filepath from `startPrint` or `print_project_file`. */
/** Where `/cache` lives for the print command: on the P2S the printer's FTP root is its USB drive, so `file:///usb/cache/…`. */
internal fun landedCache(usbCache: Boolean): String = if (usbCache) "/usb/cache" else "/cache"

internal fun projectFileUrl(file: String): String {
    if ("//" in file) return file
    val clean = file.trimStart('/')
    return when {
        clean.startsWith("sdcard/") || clean.startsWith("usb/") -> "file:///$clean"
        else -> "file:///sdcard/$clean"
    }
}

private fun PrinterStorageException.isWritePathRefusal(): Boolean = code == 553 || code == 550

private fun PrinterStorageException.isMkdirNonFatal(): Boolean =
    code in 500..599 && code != 530 && code != 522

/** Sanitizes an FTP server reply for diagnostics logs so PASV addresses, passwords, or echoed filenames are not exposed. */
internal fun sanitizeFtpReply(command: String, line: String): String {
    val verb = command.substringBefore(' ')
    var detail = line.drop(4).replace(Regex("\\(.*\\)"), "")
    val arg = command.substringAfter(' ', "").trim()
    if (arg.isNotEmpty() && verb !in setOf("USER", "PBSZ", "PROT", "TYPE", "REST")) {
        detail = detail.replace(arg, "<path>")
        val base = arg.substringAfterLast('/')
        if (base.isNotEmpty() && base != arg) detail = detail.replace(base, "<file>")
    }
    return detail.take(80)
}

private fun sanitizeUploadDetail(detail: String, remotePath: String, fileName: String): String =
    detail.replace(remotePath, "<path>").replace(fileName, "<file>").take(80)

/**
 * Uploads a sliced print file [name] to the printer's storage.
 *
 * Tries `/cache/<name>` first (standard on X1C/P1/A1). On FTP 553 (or 550) refusal — such as on a P2S where `/cache`
 * is missing or not writable — tries `MKD /cache` then retries `/cache/<name>`, and then falls back across `/`,
 * `/sdcard`, and `/usb`. Remembers the working root per printer [serial] for the session so later uploads go straight
 * there. Returns the path formatted for `print_project_file`, matching where the file actually landed.
 */
suspend fun PrinterStorage.uploadPrint(
    serial: String,
    name: String,
    data: ByteArray,
    progress: (Float) -> Unit = {},
    usbCache: Boolean = false,
): String {
    val fileName = name.trim()
    require(fileName.isNotEmpty() && '/' !in fileName && '\\' !in fileName && '\r' !in fileName && '\n' !in fileName) {
        "Invalid file name"
    }
    val remembered = UploadRootCache.get(serial)
    val roots = if (remembered != null) listOf(remembered) + UPLOAD_ROOTS.filter { it != remembered } else UPLOAD_ROOTS
    val attempts = mutableListOf<String>()
    val logAttempts = mutableListOf<String>()
    var triedMkdirCache = false

    for (root in roots) {
        val remotePath = uploadRemotePath(root, fileName)
        try {
            write(remotePath, data, progress)
            if (attempts.isNotEmpty()) AppLog.log("D", "PandyFtp", "upload STOR $root -> ok")
            UploadRootCache.set(serial, root)
            val landedRoot = when {
                root == "/cache" -> landedCache(usbCache)
                root == "/" && usbCache -> "/usb"
                else -> root
            }
            return uploadPrintPath(landedRoot, fileName)
        } catch (e: PrinterStorageException) {
            if (!e.isWritePathRefusal()) throw e
            if (root == remembered) UploadRootCache.clear(serial)
            val reply = "${e.code} ${e.detail}".trim()
            val logReply = "${e.code} ${sanitizeUploadDetail(e.detail, remotePath, fileName)}".trim()
            attempts += "STOR $remotePath -> $reply"
            logAttempts += "STOR $root -> $logReply"
            AppLog.log("D", "PandyFtp", "upload STOR $root -> $logReply")
        }

        if (root == "/cache" && !triedMkdirCache) {
            triedMkdirCache = true
            val created = try {
                mkdir("/cache")
                AppLog.log("D", "PandyFtp", "upload MKD /cache -> ok")
                true
            } catch (e: UnsupportedOperationException) {
                AppLog.log("D", "PandyFtp", "upload MKD /cache -> unsupported")
                false
            } catch (e: PrinterStorageException) {
                if (!e.isMkdirNonFatal()) throw e
                val reply = "${e.code} ${e.detail}".trim()
                val logReply = "${e.code} ${sanitizeUploadDetail(e.detail, remotePath, fileName)}".trim()
                attempts += "MKD /cache -> $reply"
                logAttempts += "MKD /cache -> $logReply"
                AppLog.log("D", "PandyFtp", "upload MKD /cache -> $logReply")
                false
            }
            if (created) {
                try {
                    write(remotePath, data, progress)
                    AppLog.log("D", "PandyFtp", "upload STOR /cache (after MKD) -> ok")
                    UploadRootCache.set(serial, root)
                    return uploadPrintPath(landedCache(usbCache), fileName)
                } catch (e: PrinterStorageException) {
                    if (!e.isWritePathRefusal()) throw e
                    val reply = "${e.code} ${e.detail}".trim()
                    val logReply = "${e.code} ${sanitizeUploadDetail(e.detail, remotePath, fileName)}".trim()
                    attempts += "STOR $remotePath (after MKD /cache) -> $reply"
                    logAttempts += "STOR /cache (after MKD) -> $logReply"
                    AppLog.log("D", "PandyFtp", "upload STOR /cache (after MKD) -> $logReply")
                }
            }
        }
    }

    AppLog.log("D", "PandyFtp", "upload failed across all roots: ${logAttempts.joinToString("; ")}")
    throw ApiException(
        "Couldn't upload print file to the printer. Printers like the P2S accept uploads only onto a USB drive or SD card: " +
            "insert one (with free space) and try again. (Tried: ${attempts.joinToString("; ")})"
    )
}

/** What the file manager browses: the printer's own storage (the demo has a pretend one). */
interface PrinterFiles {
    suspend fun listFiles(dir: String): List<FileEntry>
    suspend fun deleteFile(path: String)
}

expect fun printerStorage(c: LanConfig): PrinterStorage

/** Inflates raw DEFLATE data (zip method 8) of known [size]. */
expect fun inflateRaw(data: ByteArray, size: Int): ByteArray

/** Saves bytes to the app's cache and returns a local address a player can open. */
expect suspend fun cacheFile(name: String, bytes: ByteArray): String

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
private val LIST_LINE = Regex("""^([d-])\S+\s+\d+\s+\S+\s+\S+\s+(\d+)\s+(\w{3})\s+(\d+)\s+(\d{1,2}:\d{2}|\d{4})\s+(.+)$""")
private const val MAX_ZIP_ENTRY_BYTES = 8L * 1024 * 1024
private const val MAX_ZIP_DIRECTORY_BYTES = 8L * 1024 * 1024

/** Parses `LIST` lines (Unix `ls -l` style). [year] and [month] (1–12) are today's, to place dates shown with a time. */
fun parseList(lines: List<String>, year: Int, month: Int): List<FileEntry> = lines.mapNotNull { l ->
    val m = LIST_LINE.find(l.trimEnd()) ?: return@mapNotNull null
    val (type, size, mon, day, yt, name) = m.destructured
    val mi = MONTHS.indexOf(mon) + 1
    val (y, time) = if (':' in yt) (if (mi > month) year - 1 else year) to yt.padStart(5, '0') else yt.toInt() to "00:00"
    FileEntry(name, size.toLong(), "$y-${mi.toString().padStart(2, '0')}-${day.padStart(2, '0')}T$time", type == "d")
}

private fun ByteArray.u16(i: Int) = (this[i].toInt() and 0xFF) or ((this[i + 1].toInt() and 0xFF) shl 8)
private fun ByteArray.u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)

/**
 * Reads the first entry of the zip whose name matches [wanted] (checked in order of [wanted]'s preference: the first
 * pattern that matches any entry wins). [fetch] reads [len] bytes at [offset] of a zip of [total] bytes.
 */
suspend fun zipEntry(total: Long, wanted: List<Regex>, fetch: suspend (offset: Long, len: Int) -> ByteArray): Pair<String, ByteArray>? =
    zipEntry(total, wanted, MAX_ZIP_ENTRY_BYTES, fetch)

suspend fun zipEntry(total: Long, wanted: List<Regex>, maxSize: Long, fetch: suspend (offset: Long, len: Int) -> ByteArray): Pair<String, ByteArray>? {
    if (total < 22 || maxSize < 0) return null
    suspend fun exact(offset: Long, length: Int): ByteArray? {
        if (offset > total || length.toLong() > total - offset) return null // offsets and lengths come from unsigned zip fields: never negative
        return fetch(offset, length).takeIf { it.size == length }
    }
    val tailLen = minOf(total, 65_557L).toInt()
    val tail = exact(total - tailLen, tailLen) ?: return null
    var e = tail.size - 22
    while (e >= 0 && tail.u32(e) != 0x06054b50L) e--
    if (e < 0) return null
    val cdSizeLong = tail.u32(e + 12)
    val cdOffset = tail.u32(e + 16)
    if (cdSizeLong > MAX_ZIP_DIRECTORY_BYTES || cdOffset > total || cdSizeLong > total - cdOffset) return null
    val cdSize = cdSizeLong.toInt()
    val cdInTail = cdOffset - (total - tailLen)
    val cd = if (cdInTail >= 0) {
        tail.copyOfRange(cdInTail.toInt(), cdInTail.toInt() + cdSize)
    } else exact(cdOffset, cdSize) ?: return null
    data class Ent(val name: String, val method: Int, val comp: Long, val size: Long, val local: Long)
    val ents = mutableListOf<Ent>()
    var i = 0
    while (i + 46 <= cd.size && cd.u32(i) == 0x02014b50L) {
        val n = cd.u16(i + 28); val x = cd.u16(i + 30); val c = cd.u16(i + 32)
        val end = i.toLong() + 46 + n + x + c
        if (end > cd.size) return null
        ents += Ent(cd.copyOfRange(i + 46, i + 46 + n).decodeToString(), cd.u16(i + 10), cd.u32(i + 20), cd.u32(i + 24), cd.u32(i + 42))
        i += 46 + n + x + c
    }
    val hit = wanted.firstNotNullOfOrNull { r -> ents.firstOrNull { r.matches(it.name) } } ?: return null
    if (hit.size > maxSize || hit.comp > Int.MAX_VALUE) return null
    val head = exact(hit.local, 30) ?: return null
    val start = hit.local + 30 + head.u16(26) + head.u16(28)
    if (start > total || hit.comp > total - start) return null
    val raw = exact(start, hit.comp.toInt()) ?: return null
    val bytes = when (hit.method) {
        0 -> raw.takeIf { hit.comp == hit.size }
        8 -> runCatching { inflateRaw(raw, hit.size.toInt()) }.getOrNull()
        else -> null
    } ?: return null
    return hit.name to bytes
}

/** Parsed per-plate metadata from a 3MF's `Metadata/slice_info.config`. */
data class SlicePlateInfo(
    val objects: Map<Int, String> = emptyMap(),
    val weightGrams: Double? = null,
    val lengthMeters: Double? = null,
    val filaments: List<Map<String, String>> = emptyList()
)

fun slicePlateInfo(xml: String, plate: Int?): SlicePlateInfo {
    val plates = xml.split("<plate>").drop(1)
    val p = when {
        plate != null -> plates.firstOrNull { Regex("""key="index"\s+value="$plate"""").containsMatchIn(it) } ?: plates.firstOrNull()
        plates.size == 1 -> plates.first()
        else -> null
    } ?: return SlicePlateInfo()
    val meta = Regex("""<metadata\s+([^>]*)/?>""").findAll(p).mapNotNull { m ->
        val a = Regex("""(\w+)="([^"]*)"""").findAll(m.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
        val k = a["key"] ?: return@mapNotNull null
        k to (a["value"] ?: "")
    }.toMap()
    val objects = Regex("""<object\s+([^>]*)/?>""").findAll(p).mapNotNull { m ->
        val a = Regex("""(\w+)="([^"]*)"""").findAll(m.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
        (a["identify_id"]?.toIntOrNull() ?: return@mapNotNull null) to (a["name"] ?: "")
    }.toMap()
    val filaments = Regex("""<filament\s+([^>]*)/?>""").findAll(p).map { m ->
        Regex("""(\w+)="([^"]*)"""").findAll(m.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
    }.toList()
    val weight = meta["weight"]?.toDoubleOrNull()
        ?: filaments.sumOf { it["used_g"]?.toDoubleOrNull() ?: 0.0 }.takeIf { it > 0 }
    val length = meta["length"]?.toDoubleOrNull()?.let { it / 1000.0 }
        ?: filaments.sumOf { it["used_m"]?.toDoubleOrNull() ?: 0.0 }.takeIf { it > 0 }
    return SlicePlateInfo(objects, weight, length, filaments)
}

/** Objects on a plate from a 3MF's Metadata/slice_info.config: identify_id → name. */
fun sliceObjects(xml: String, plate: Int): Map<Int, String> = slicePlateInfo(xml, plate).objects
