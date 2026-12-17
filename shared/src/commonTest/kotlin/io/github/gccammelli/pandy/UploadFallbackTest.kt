package io.github.gccammelli.pandy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

class UploadFallbackTest {
    private class FakeStorage(
        private val writableDirs: MutableSet<String> = mutableSetOf("/cache"),
        private val mkdirResult: ((String) -> Unit)? = null,
        private val failWriteWith: ((String) -> Throwable?)? = null,
    ) : PrinterStorage {
        val ops = mutableListOf<String>()
        val files = mutableMapOf<String, ByteArray>()

        override suspend fun list(dir: String): List<FileEntry> {
            val prefix = if (dir == "/") "/" else "${dir.trimEnd('/')}/"
            return files.entries.mapNotNull { (path, data) ->
                val parent = path.substringBeforeLast('/').ifEmpty { "/" }
                if (parent != dir) null
                else FileEntry(path.substringAfterLast('/'), data.size.toLong(), "2026-12-01T10:00", false)
            }
        }

        override suspend fun read(path: String, offset: Long, length: Int): ByteArray =
            files.getValue(path).let {
                it.copyOfRange(offset.toInt(), if (length < 0) it.size else (offset + length).toInt().coerceAtMost(it.size))
            }

        override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) {
            ops += "STOR $path"
            failWriteWith?.invoke(path)?.let { throw it }
            val dir = path.substringBeforeLast('/').ifEmpty { "/" }
            if (dir !in writableDirs) throw PrinterStorageException(553, "Could not create file.")
            files[path] = data
            progress(1f)
        }

        override suspend fun mkdir(dir: String) {
            ops += "MKD $dir"
            mkdirResult?.invoke(dir) ?: throw PrinterStorageException(550, "Create directory operation failed.")
        }
    }

    private class FakeLink : LanLink {
        val sent = mutableListOf<JsonObject>()
        override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
            onConnected()
            onMessage("""{"print":{"command":"push_status","gcode_state":"IDLE"}}""")
            awaitCancellation()
        }
        override fun publish(payload: String) { sent += json.parseToJsonElement(payload).jsonObject }
        override fun close() = Unit
    }

    private fun p2s(serial: String) = LanConfig("192.0.2.50", serial, "test-code", "P2S")
    private fun x1c(serial: String) = LanConfig("192.0.2.51", serial, "test-code", "X1C")

    @BeforeTest fun resetCaches() {
        UploadRootCache.clearAll()
        AppLog.clear()
    }

    @Test fun x1cCacheUploadRemainsUnchangedAndUsesLegacySdcardCacheUrl() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/cache"))
        val link = FakeLink()
        val printer = DirectPrinter(x1c("X1C-001"), true, { link }, { storage })
        try {
            printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
            var progress = 0f
            val landed = printer.upload("benchy.gcode.3mf", byteArrayOf(1, 2, 3)) { progress = it }
            assertEquals("cache/benchy.gcode.3mf", landed)
            assertEquals(1f, progress)
            assertEquals(listOf("STOR /cache/benchy.gcode.3mf"), storage.ops)
            assertContentEquals(byteArrayOf(1, 2, 3), storage.files["/cache/benchy.gcode.3mf"])

            printer.post("/api/services/bambu_lab/print_project_file", buildJsonObject { put("filepath", landed) }.toString())
            val print = link.sent.last().o("print")!!
            assertEquals("file:///sdcard/cache/benchy.gcode.3mf", print.s("url"))
            assertEquals("benchy.gcode.3mf", print.s("file"))
        } finally { printer.stop() }
    }

    @Test fun p2sFirstWriteToCacheReturnsUsbCacheUrl() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/cache"))
        val printer = DirectPrinter(p2s("P2S-CACHE"), storageFactory = { storage })
        try {
            assertEquals("file:///usb/cache/ok.gcode.3mf", printer.upload("ok.gcode.3mf", byteArrayOf(1)))
            assertEquals(listOf("STOR /cache/ok.gcode.3mf"), storage.ops)
        } finally { printer.stop() }
    }

    @Test fun missingCacheIsCreatedWithMkdAndRetriedOn553() = runBlocking<Unit> {
        val dirs = mutableSetOf<String>()
        val storage = FakeStorage(dirs, mkdirResult = { dir -> dirs += dir })
        val printer = DirectPrinter(p2s("P2S-MKD"), storageFactory = { storage })
        try {
            val landed = printer.upload("cube.gcode.3mf", byteArrayOf(4, 5))
            assertEquals("file:///usb/cache/cube.gcode.3mf", landed)
            assertEquals(
                listOf("STOR /cache/cube.gcode.3mf", "MKD /cache", "STOR /cache/cube.gcode.3mf"),
                storage.ops
            )
            assertContentEquals(byteArrayOf(4, 5), storage.files["/cache/cube.gcode.3mf"])
            val log = AppLog.snapshot().filter { "PandyFtp" in it }.joinToString("\n")
            assertTrue("upload STOR /cache -> 553 Could not create file." in log, log)
            assertTrue("upload MKD /cache -> ok" in log, log)
            assertTrue("upload STOR /cache (after MKD) -> ok" in log, log)
        } finally { printer.stop() }
    }

    @Test fun fallsBackToRootRemembersPerPrinterAndStartsMatchingUrl() = runBlocking<Unit> {
        val p2sStorage = FakeStorage(mutableSetOf("/"))
        val p2sLink = FakeLink()
        val p2sPrinter = DirectPrinter(p2s("P2S-ROOT"), true, { p2sLink }, { p2sStorage })

        val x1cStorage = FakeStorage(mutableSetOf("/cache"))
        val x1cPrinter = DirectPrinter(x1c("X1C-OTHER"), storageFactory = { x1cStorage })
        try {
            p2sPrinter.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
            val first = p2sPrinter.upload("plate1.gcode.3mf", byteArrayOf(7, 8))
            assertEquals("file:///usb/plate1.gcode.3mf", first)
            assertEquals(
                listOf("STOR /cache/plate1.gcode.3mf", "MKD /cache", "STOR /plate1.gcode.3mf"),
                p2sStorage.ops
            )

            p2sPrinter.post("/api/services/bambu_lab/print_project_file", buildJsonObject { put("filepath", first) }.toString())
            val print = p2sLink.sent.last().o("print")!!
            assertEquals("file:///usb/plate1.gcode.3mf", print.s("url"))
            assertEquals("plate1.gcode.3mf", print.s("file"))
            assertEquals("plate1", print.s("subtask_name"))

            // Second upload to the same printer goes straight to the remembered root ("/").
            p2sStorage.ops.clear()
            val second = p2sPrinter.upload("plate2.gcode.3mf", byteArrayOf(9))
            assertEquals("file:///usb/plate2.gcode.3mf", second)
            assertEquals(listOf("STOR /plate2.gcode.3mf"), p2sStorage.ops)

            // Another printer still uses its own root (/cache).
            val other = x1cPrinter.upload("other.gcode.3mf", byteArrayOf(1))
            assertEquals("cache/other.gcode.3mf", other)
            assertEquals(listOf("STOR /cache/other.gcode.3mf"), x1cStorage.ops)
        } finally {
            p2sPrinter.stop()
            x1cPrinter.stop()
        }
    }

    @Test fun fallsBackToSdcardWithoutDoublingPrefix() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/sdcard"))
        val link = FakeLink()
        val printer = DirectPrinter(p2s("P2S-SD"), true, { link }, { storage })
        try {
            printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
            val landed = printer.upload("part.gcode.3mf", byteArrayOf(1, 2))
            assertEquals("file:///sdcard/part.gcode.3mf", landed)
            assertEquals(
                listOf("STOR /cache/part.gcode.3mf", "MKD /cache", "STOR /part.gcode.3mf", "STOR /sdcard/part.gcode.3mf"),
                storage.ops
            )

            printer.post("/api/services/bambu_lab/print_project_file", buildJsonObject { put("filepath", landed) }.toString())
            val print = link.sent.last().o("print")!!
            assertEquals("file:///sdcard/part.gcode.3mf", print.s("url"))
            assertEquals("part.gcode.3mf", print.s("file"))
        } finally { printer.stop() }
    }

    @Test fun fallsBackToUsbUsesUsbUrlAndAppearsInHistory() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/usb"))
        val link = FakeLink()
        val printer = DirectPrinter(p2s("P2S-USB"), true, { link }, { storage })
        try {
            printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
            val landed = printer.upload("usbpart.gcode.3mf", byteArrayOf(3, 4))
            assertEquals("file:///usb/usbpart.gcode.3mf", landed)
            assertEquals(
                listOf(
                    "STOR /cache/usbpart.gcode.3mf",
                    "MKD /cache",
                    "STOR /usbpart.gcode.3mf",
                    "STOR /sdcard/usbpart.gcode.3mf",
                    "STOR /usb/usbpart.gcode.3mf",
                ),
                storage.ops
            )

            printer.post("/api/services/bambu_lab/print_project_file", buildJsonObject { put("filepath", landed) }.toString())
            val print = link.sent.last().o("print")!!
            assertEquals("file:///usb/usbpart.gcode.3mf", print.s("url"))
            assertEquals("usbpart.gcode.3mf", print.s("file"))
            assertTrue(printer.get("/api/bambu_lab/print_history").contains("usbpart.gcode.3mf"))
        } finally { printer.stop() }
    }

    @Test fun staleRememberedRootIsClearedAndFallsBackToAnotherWorkingRoot() = runBlocking<Unit> {
        val dirs = mutableSetOf("/")
        val storage = FakeStorage(dirs)
        val printer = DirectPrinter(p2s("P2S-REMOUNT"), storageFactory = { storage })
        try {
            assertEquals("file:///usb/first.gcode.3mf", printer.upload("first.gcode.3mf", byteArrayOf(1)))
            storage.ops.clear()

            // "/" stops working and "/usb" is now the writable root.
            dirs.clear()
            dirs += "/usb"
            val landed = printer.upload("second.gcode.3mf", byteArrayOf(2))
            assertEquals("file:///usb/second.gcode.3mf", landed)
            assertEquals(
                listOf(
                    "STOR /second.gcode.3mf",
                    "STOR /cache/second.gcode.3mf",
                    "MKD /cache",
                    "STOR /sdcard/second.gcode.3mf",
                    "STOR /usb/second.gcode.3mf",
                ),
                storage.ops
            )

            // Subsequent upload uses the newly remembered "/usb".
            storage.ops.clear()
            assertEquals("file:///usb/third.gcode.3mf", printer.upload("third.gcode.3mf", byteArrayOf(3)))
            assertEquals(listOf("STOR /usb/third.gcode.3mf"), storage.ops)
        } finally { printer.stop() }
    }

    @Test fun allAttemptsFailingReportsEveryPathAndReplyAndLogsToDiagnostics() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf())
        val printer = DirectPrinter(p2s("P2S-RO"), storageFactory = { storage })
        try {
            val error = assertFailsWith<ApiException> { printer.upload("model.gcode.3mf", byteArrayOf(1)) }
            val message = error.message!!
            for (expected in listOf(
                "STOR /cache/model.gcode.3mf -> 553 Could not create file.",
                "MKD /cache -> 550 Create directory operation failed.",
                "STOR /model.gcode.3mf -> 553 Could not create file.",
                "STOR /sdcard/model.gcode.3mf -> 553 Could not create file.",
                "STOR /usb/model.gcode.3mf -> 553 Could not create file.",
            )) {
                assertTrue(expected in message, "Missing '$expected' in: $message")
            }
            val log = AppLog.snapshot().filter { "PandyFtp" in it }.joinToString("\n")
            assertTrue("upload STOR /cache -> 553 Could not create file." in log, log)
            assertTrue("upload MKD /cache -> 550 Create directory operation failed." in log, log)
            assertTrue("upload STOR / -> 553 Could not create file." in log, log)
            assertTrue("upload STOR /sdcard -> 553 Could not create file." in log, log)
            assertTrue("upload STOR /usb -> 553 Could not create file." in log, log)
        } finally { printer.stop() }
    }

    @Test fun nonPathErrorsFailFastWithoutTryingFallbackRoots() = runBlocking<Unit> {
        for (code in listOf(530, 522, 552, 421)) {
            val storage = FakeStorage(failWriteWith = { PrinterStorageException(code, "Fatal error $code") })
            val err = assertFailsWith<PrinterStorageException> {
                storage.uploadPrint("P2S-ERR-$code", "model.gcode.3mf", byteArrayOf(1))
            }
            assertEquals(code, err.code)
            assertEquals(listOf("STOR /cache/model.gcode.3mf"), storage.ops)
        }

        // Auth/TLS errors during MKD /cache also rethrow immediately.
        val mkdirAuthFail = FakeStorage(
            writableDirs = mutableSetOf(),
            mkdirResult = { throw PrinterStorageException(530, "Login incorrect") }
        )
        assertEquals(530, assertFailsWith<PrinterStorageException> {
            mkdirAuthFail.uploadPrint("P2S-MKD-530", "model.gcode.3mf", byteArrayOf(1))
        }.code)
        assertEquals(listOf("STOR /cache/model.gcode.3mf", "MKD /cache"), mkdirAuthFail.ops)
    }

    @Test fun storageWithoutMkdirOverrideStillFallsBackToAlternativeRoots() = runBlocking<Unit> {
        val writes = mutableListOf<String>()
        val storage = object : PrinterStorage {
            override suspend fun list(dir: String) = emptyList<FileEntry>()
            override suspend fun read(path: String, offset: Long, length: Int) = byteArrayOf()
            override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) {
                writes += path
                if (path.startsWith("/cache/")) throw PrinterStorageException(553, "Could not create file.")
            }
        }
        assertEquals("model.gcode.3mf", storage.uploadPrint("P2S-NOMKD", "model.gcode.3mf", byteArrayOf(1)))
        assertEquals(listOf("/cache/model.gcode.3mf", "/model.gcode.3mf"), writes)
    }

    @Test fun slicerClientReturnsFallbackPathWhereFileLanded() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/"))
        HttpClient(MockEngine {
            respond(
                byteArrayOf(1, 2, 3),
                headers = headersOf("Content-Disposition" to listOf("attachment; filename=\"result.gcode.3mf\""))
            )
        }).use { http ->
            val client = SlicerClient("slicer.local", null, http = http, storageFactory = { storage })
            val (path, _) = client.sliceAndUpload(byteArrayOf(9), 1, "model.3mf", p2s("P2S-SLICER"))
            assertEquals("file:///usb/result.gcode.3mf", path)
            assertContentEquals(byteArrayOf(1, 2, 3), storage.files["/result.gcode.3mf"])
        }
    }

    @Test fun projectFileUrlHandlesAllRootsAndExplicitSchemes() {
        assertEquals("file:///sdcard/cache/a.3mf", projectFileUrl("cache/a.3mf"))
        assertEquals("file:///sdcard/cache/a.3mf", projectFileUrl("/cache/a.3mf"))
        assertEquals("file:///sdcard/a.3mf", projectFileUrl("a.3mf"))
        assertEquals("file:///sdcard/a.3mf", projectFileUrl("/a.3mf"))
        assertEquals("file:///sdcard/a.3mf", projectFileUrl("sdcard/a.3mf"))
        assertEquals("file:///sdcard/a.3mf", projectFileUrl("/sdcard/a.3mf"))
        assertEquals("file:///usb/a.3mf", projectFileUrl("usb/a.3mf"))
        assertEquals("file:///usb/a.3mf", projectFileUrl("/usb/a.3mf"))
        assertEquals("file:///usb/a.3mf", projectFileUrl("file:///usb/a.3mf"))
        assertEquals("ftp:///cache/a.3mf", projectFileUrl("ftp:///cache/a.3mf"))
        assertEquals("https://files.example/a.3mf", projectFileUrl("https://files.example/a.3mf"))
    }

    @Test fun uploadPrintRejectsInvalidFileNames() = runBlocking<Unit> {
        val storage = FakeStorage(mutableSetOf("/cache"))
        for (bad in listOf("", "  ", "sub/a.3mf", "sub\\a.3mf", "a.3mf\rDELE", "a.3mf\r\nDELE /x", "a.3mf\nb")) {
            assertFailsWith<IllegalArgumentException> { storage.uploadPrint("P2S-BAD", bad, byteArrayOf(1)) }
        }
        assertTrue(storage.ops.isEmpty())
    }

    @Test fun diagnosticsSanitizesEchoedPathsFilenamesAndPasvAddresses() = runBlocking<Unit> {
        assertEquals(
            "Could not create <path>",
            sanitizeFtpReply("STOR /cache/private-part.gcode.3mf", "553 Could not create /cache/private-part.gcode.3mf")
        )
        assertEquals(
            "Cannot write <file>",
            sanitizeFtpReply("STOR /cache/private-part.gcode.3mf", "553 Cannot write private-part.gcode.3mf")
        )
        assertEquals(
            "Entering Passive Mode .",
            sanitizeFtpReply("PASV", "227 Entering Passive Mode (192,0,2,50,195,80).")
        )
        val storage = FakeStorage(
            writableDirs = mutableSetOf("/"),
            failWriteWith = { path ->
                if (path.startsWith("/cache/")) PrinterStorageException(553, "Cannot create $path") else null
            }
        )
        assertEquals("private-part.gcode.3mf", storage.uploadPrint("P2S-LOG", "private-part.gcode.3mf", byteArrayOf(1)))
        val log = AppLog.snapshot().filter { "PandyFtp" in it }.joinToString("\n")
        assertFalse("private-part" in log, log)
        assertTrue("upload STOR /cache -> 553 Cannot create <path>" in log, log)
    }

    @Test fun uploadRootCacheIgnoresBlankSerialsAndTracksPerPrinter() {
        UploadRootCache.set("", "/usb")
        UploadRootCache.set("   ", "/sdcard")
        assertNull(UploadRootCache.get(""))
        assertNull(UploadRootCache.get("   "))

        UploadRootCache.set("P2S-CACHE", "/usb")
        assertEquals("/usb", UploadRootCache.get("P2S-CACHE"))
        UploadRootCache.clear("")
        UploadRootCache.clear("   ")
        assertEquals("/usb", UploadRootCache.get("P2S-CACHE"))

        UploadRootCache.clear("P2S-CACHE")
        assertNull(UploadRootCache.get("P2S-CACHE"))
    }

    @Test fun uploadPrintPathFormatsStandardAndCustomRoots() {
        assertEquals("cache/part.3mf", uploadPrintPath("/cache", "part.3mf"))
        assertEquals("part.3mf", uploadPrintPath("/", "part.3mf"))
        assertEquals("file:///sdcard/part.3mf", uploadPrintPath("/sdcard", "part.3mf"))
        assertEquals("file:///usb/part.3mf", uploadPrintPath("/usb", "part.3mf"))
        assertEquals("custom/part.3mf", uploadPrintPath("/custom", "part.3mf"))
        assertEquals("mnt/prints/part.3mf", uploadPrintPath("/mnt/prints/", "part.3mf"))
    }

    @Test fun fallsBackOn550StorRefusalJustLike553() = runBlocking<Unit> {
        val storage = FakeStorage(
            writableDirs = mutableSetOf("/"),
            failWriteWith = { path ->
                if (path.startsWith("/cache/")) PrinterStorageException(550, "Permission denied") else null
            }
        )
        assertEquals("part.gcode.3mf", storage.uploadPrint("P2S-550", "part.gcode.3mf", byteArrayOf(1, 2)))
        assertEquals(listOf("STOR /cache/part.gcode.3mf", "MKD /cache", "STOR /part.gcode.3mf"), storage.ops)
        assertContentEquals(byteArrayOf(1, 2), storage.files["/part.gcode.3mf"])
    }

    @Test fun mkdirNon5xxAndTlsErrorsFailFastWithoutTryingFallbackRoots() = runBlocking<Unit> {
        for (code in listOf(522, 421, 600)) {
            val storage = FakeStorage(
                writableDirs = mutableSetOf(),
                mkdirResult = { throw PrinterStorageException(code, "MKD fatal $code") }
            )
            val err = assertFailsWith<PrinterStorageException> {
                storage.uploadPrint("P2S-MKD-$code", "model.gcode.3mf", byteArrayOf(1))
            }
            assertEquals(code, err.code)
            assertEquals(listOf("STOR /cache/model.gcode.3mf", "MKD /cache"), storage.ops)
        }
    }

    @Test fun retryAfterSuccessfulMkdFallsBackOnPathRefusalAndFailsFastOnNonPathError() = runBlocking<Unit> {
        // MKD /cache succeeds, yet the retry STOR /cache still fails with 550 -> sanitize log and fall back to /.
        var cacheWrites = 0
        val fallbackStorage = FakeStorage(
            writableDirs = mutableSetOf("/"),
            mkdirResult = {},
            failWriteWith = { path ->
                if (path.startsWith("/cache/")) {
                    cacheWrites++
                    if (cacheWrites == 1) PrinterStorageException(553, "Missing $path")
                    else PrinterStorageException(550, "Still blocked $path")
                } else null
            }
        )
        assertEquals("secret-part.gcode.3mf", fallbackStorage.uploadPrint("P2S-RETRY-FB", "secret-part.gcode.3mf", byteArrayOf(5)))
        assertEquals(
            listOf(
                "STOR /cache/secret-part.gcode.3mf",
                "MKD /cache",
                "STOR /cache/secret-part.gcode.3mf",
                "STOR /secret-part.gcode.3mf",
            ),
            fallbackStorage.ops
        )
        val log = AppLog.snapshot().filter { "PandyFtp" in it }.joinToString("\n")
        assertTrue("upload STOR /cache (after MKD) -> 550 Still blocked <path>" in log, log)
        assertFalse("secret-part" in log, log)

        // When all roots fail after MKD /cache succeeded, the summary includes the post-MKD retry refusal.
        val allFail = FakeStorage(
            writableDirs = mutableSetOf(),
            mkdirResult = {},
            failWriteWith = { PrinterStorageException(553, "Read-only storage") }
        )
        val err = assertFailsWith<ApiException> { allFail.uploadPrint("P2S-RETRY-ALL", "part.gcode.3mf", byteArrayOf(1)) }
        assertTrue("STOR /cache/part.gcode.3mf (after MKD /cache) -> 553 Read-only storage" in err.message!!, err.message)

        // When the retry STOR /cache fails with a non-path error (e.g. 552 disk full), rethrow immediately without trying /.
        var attempts = 0
        val failFast = FakeStorage(
            writableDirs = mutableSetOf("/"),
            mkdirResult = {},
            failWriteWith = { path ->
                if (path.startsWith("/cache/")) {
                    attempts++
                    if (attempts == 1) PrinterStorageException(553, "No /cache")
                    else PrinterStorageException(552, "Storage full")
                } else null
            }
        )
        assertEquals(552, assertFailsWith<PrinterStorageException> {
            failFast.uploadPrint("P2S-RETRY-552", "part.gcode.3mf", byteArrayOf(1))
        }.code)
        assertEquals(listOf("STOR /cache/part.gcode.3mf", "MKD /cache", "STOR /cache/part.gcode.3mf"), failFast.ops)
    }

    @Test fun findJobFileAndCoverRetryUseAndInvalidateCachedAlternateRoot() = runBlocking<Unit> {
        val serial = "P2S-USB-JOB"
        val storage = FakeStorage(mutableSetOf("/usb"))
        val usbLists = MutableStateFlow(0)
        val countingStorage = object : PrinterStorage by storage {
            override suspend fun list(dir: String): List<FileEntry> {
                val result = storage.list(dir)
                if (dir == "/usb") usbLists.update { it + 1 }
                return result
            }
        }
        val report = """{"print":{"command":"push_status","gcode_state":"RUNNING","mc_percent":10,"subtask_name":"DemoPart","gcode_file":"plate_1.gcode"}}"""
        val emitReady = CompletableDeferred<(String) -> Unit>()
        val link = object : LanLink {
            override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                emitReady.complete(onMessage)
                onConnected()
                onMessage(report)
                awaitCancellation()
            }
            override fun publish(payload: String) = Unit
            override fun close() = Unit
        }
        UploadRootCache.set(serial, "/usb")
        val printer = DirectPrinter(p2s(serial), true, { link }, { countingStorage }, jobRetryMs = 20)
        try {
            printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
            // Wait for the initial lookup (with empty /usb) to complete and publish the missed job (invalidating /usb cache).
            val firstLookupDone = CompletableDeferred<Unit>()
            val stream = CoroutineScope(Dispatchers.Default).launch {
                printer.stream(buildJsonObject {}) { ev ->
                    if (ev.o("a")?.keys?.any { it.endsWith("cover_image") } == true) firstLookupDone.complete(Unit)
                }
            }
            try {
                withTimeout(5000) { firstLookupDone.await() }
            } finally { stream.cancel() }
            assertEquals(1, usbLists.value)
            assertEquals("No job picture", assertFailsWith<ApiException> {
                printer.bytes("/api/image_proxy/image.pandy_p2s_usb_job_cover_image?v=k")
            }.message)

            // Now the file lands in /usb; a status tick after jobRetryMs must re-list /usb and load the cover.
            storage.files["/usb/DemoPart.3mf"] = storedZip("Metadata/plate_1.png" to "usb-cover")
            val emit = emitReady.await()
            var cover: String? = null
            withTimeout(5000) {
                while (cover == null) {
                    emit(report)
                    delay(40)
                    cover = runCatching {
                        printer.bytes("/api/image_proxy/image.pandy_p2s_usb_job_cover_image?v=k").decodeToString()
                    }.getOrNull()
                }
            }
            assertEquals("usb-cover", cover)
            assertTrue(usbLists.value >= 2, "Expected /usb listing cache to be invalidated after cover miss (usbLists=${usbLists.value})")
        } finally { printer.stop() }
    }

    @Test fun standardCachedRootsDoNotDuplicateHistoryOrBreakJobLookup() = runBlocking<Unit> {
        for (root in listOf("/cache", "/")) {
            val serial = if (root == "/cache") "P2S-STD-CACHE" else "P2S-STD-ROOT"
            UploadRootCache.set(serial, root)
            val storage = FakeStorage(mutableSetOf(root))
            val path = if (root == "/") "/Cube.3mf" else "/cache/Cube.3mf"
            storage.files[path] = storedZip("Metadata/plate_1.png" to "std-cover")
            val report = """{"print":{"command":"push_status","gcode_state":"RUNNING","mc_percent":5,"subtask_name":"Cube","gcode_file":"plate_1.gcode"}}"""
            val link = object : LanLink {
                override suspend fun run(onConnected: () -> Unit, onMessage: (String) -> Unit) {
                    onConnected()
                    onMessage(report)
                    awaitCancellation()
                }
                override fun publish(payload: String) = Unit
                override fun close() = Unit
            }
            val printer = DirectPrinter(p2s(serial), true, { link }, { storage })
            try {
                printer.ws(listOf(buildJsonObject { put("type", "config/entity_registry/list") }))
                val files = json.parseToJsonElement(printer.get("/api/bambu_lab/print_history")).jsonObject["files"]!!.jsonArray
                assertEquals(1, files.size, "root=$root should not duplicate history entries")
                assertEquals("Cube.3mf", files.single().jsonObject.s("filename"))

                val covered = CompletableDeferred<Unit>()
                val stream = CoroutineScope(Dispatchers.Default).launch {
                    printer.stream(buildJsonObject {}) { ev ->
                        if (ev.o("a")?.keys?.any { it.endsWith("cover_image") } == true) covered.complete(Unit)
                    }
                }
                try {
                    withTimeout(5000) { covered.await() }
                } finally { stream.cancel() }
                val entity = "image.pandy_${serial.lowercase().replace('-', '_')}_cover_image"
                assertEquals("std-cover", printer.bytes("/api/image_proxy/$entity?v=k").decodeToString())
            } finally { printer.stop() }
        }
    }
}
