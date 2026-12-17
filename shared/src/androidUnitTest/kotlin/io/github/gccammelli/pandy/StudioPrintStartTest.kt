// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy

import io.github.gccammelli.pandy.studio.ui.StudioPrint
import io.github.gccammelli.pandy.studio.ui.sendStudioPrint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class StudioPrintStartTest {
    private class Values(val data: MutableMap<String, String> = mutableMapOf()) : KeyValue, SecretStore {
        override fun getString(key: String) = data[key]
        override fun putString(key: String, value: String?) { if (value == null) data.remove(key) else data[key] = value }
        override fun get(key: String) = getString(key)
        override fun set(key: String, value: String?) = putString(key, value)
        override fun clear() = data.clear()
    }

    @Test fun withoutAStartHookTheBackendStartsThePrintAndTheFirstLanIsRemembered() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            Repo.stop()
            Repo::class.java.getDeclaredField("store").apply { isAccessible = true }.set(Repo, null)
            Repo.init(PlatformStorage(Values(), Values(), object : AppFiles {
                override fun read(name: String): ByteArray? = null
                override fun write(name: String, bytes: ByteArray) = Unit
                override fun delete(name: String) = Unit
            }))
            Repo.startDemo()
            val printer = withContext(Dispatchers.Default) { withTimeout(5000) { Repo.state.first { it.live && !it.printers.isNullOrEmpty() } } }.printers!!.first()
            assertNull(Repo.lan)
            val stop = printer.info.ids.getValue("button.stop")
            Repo.ha!!.post("/api/services/button/press", """{"entity_id":"$stop"}""") // the demo printer is mid-print: finish it
            withContext(Dispatchers.Default) { withTimeout(5000) { Repo.state.first { st -> st.printers?.firstOrNull { it.serial == printer.serial }?.printing == false } } }
            val storage = object : PrinterStorage {
                override suspend fun list(dir: String) = emptyList<FileEntry>()
                override suspend fun read(path: String, offset: Long, length: Int) = ByteArray(0)
                override suspend fun write(path: String, data: ByteArray, progress: (Float) -> Unit) {}
            }
            val print = StudioPrint(byteArrayOf(1), "Cube", "Bambu Lab X1 Carbon 0.4 nozzle", listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#FFFFFF")))
            sendStudioPrint(print, printer.serial, LanConfig("192.0.2.9", printer.serial, "code", "X1C"), false, false, false) { storage }
            assertEquals(printer.serial, Repo.lan?.serial)
        } finally { Repo.logout(); Dispatchers.resetMain() }
    }
}
