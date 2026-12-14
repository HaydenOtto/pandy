package io.github.gccammelli.pandy

import kotlin.test.*

class RepositorySettingsTest {
    @Test fun deviceSlicerAndNotificationSettingsStayIndependent() {
        val settings = mutableMapOf<String, String>()
        val secrets = mutableMapOf<String, String>()
        Repo.init(PlatformStorage(object : KeyValue {
            override fun getString(key: String) = settings[key]
            override fun putString(key: String, value: String?) { if (value == null) settings.remove(key) else settings[key] = value }
            override fun clear() = settings.clear()
        }, object : SecretStore {
            override fun get(key: String) = secrets[key]
            override fun set(key: String, value: String?) { if (value == null) secrets.remove(key) else secrets[key] = value }
        }, object : AppFiles {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String, bytes: ByteArray) = Unit
            override fun delete(name: String) = Unit
        }))
        assertEquals("lan", Repo.mode); assertTrue(Repo.direct); assertFalse(Repo.connected)
        assertNull(Repo.lan); assertNull(Repo.slicer); assertNull(Repo.haApi)
        assertTrue(Repo.authHeaders().isEmpty())
        assertTrue(Repo.showUnavailable); assertTrue(Repo.notify); assertFalse(Repo.timelapseDefault)
        Repo.setShowUnavailable(false); assertFalse(Repo.showUnavailable)
        Repo.setNotify(false); assertFalse(Repo.notify)
        Repo.setTimelapseDefault(true); assertTrue(Repo.timelapseDefault)
        Repo.selected = "printer-a"; assertEquals("printer-a", Repo.selected)
        Repo.setSetting("custom", "value"); assertEquals("value", Repo.setting("custom"))
        Repo.setSetting("custom", null); assertNull(Repo.setting("custom"))
        Repo.setSlicer("  http://localhost:8737  ", "  secret  ")
        assertEquals("http://localhost:8737", Repo.slicerUrl)
        assertEquals("secret", secrets["slicer_token"])
        assertNotNull(Repo.slicer)
        assertTrue(Repo.phoneSlicerPreferred) // the phone's slicer plugin is on unless turned off
        Repo.preferPhoneSlicer(false); assertFalse(Repo.phoneSlicerPreferred)
        assertEquals("http://localhost:8737", Repo.slicerUrl); assertEquals("secret", secrets["slicer_token"])
        Repo.preferPhoneSlicer(true); assertTrue(Repo.phoneSlicerPreferred)
        Repo.setSetting("slicer_backend", "phone"); assertTrue(Repo.phoneSlicerPreferred) // what earlier versions stored
        Repo.saveLan(LanConfig("192.0.2.1", "serial", "access", "X1C"))
        assertEquals("192.0.2.1", Repo.lan?.ip)
        assertEquals("access", Repo.lan?.code)
        assertEquals("X1C", Repo.lan?.model)
        Repo.setFilamentPreset("serial", mapOf("PLA|white" to 1, "PETG|green" to 3))
        assertEquals(mapOf("PLA|white" to 1, "PETG|green" to 3), Repo.filamentPreset("serial"))
        settings["filament_preset_serial"] = "invalid,PLA|white:1,PETG|green:not-number,no-separator:2"
        assertEquals(mapOf("PLA|white" to 1), Repo.filamentPreset("serial"))
        Repo.renamePrinter("serial", "  Workshop  ")
        assertEquals("Workshop", Repo.printerName("serial"))
        assertEquals("Workshop", Repo.directName(Repo.lan!!)) // the printer picker shows it too
        assertEquals("x".repeat(39), ("x".repeat(39) + "\uD83D\uDDA8").capPrinterName()) // no half emoji at the cap
        Repo.removeDirectPrinter()
        assertNull(Repo.printerName("serial")) // disconnecting forgets the name
        assertNull(Repo.lan); assertFalse(Repo.connected)
        assertEquals("http://localhost:8737", Repo.slicerUrl)
        Repo.setSlicer(" ", " ")
        assertNull(Repo.slicerUrl); assertNull(secrets["slicer_token"])
        Repo.setFilamentPreset("serial", emptyMap()); assertTrue(Repo.filamentPreset("serial").isEmpty())
        Repo.removeHa(); assertNull(Repo.haUrl)
        assertNull(Repo.filamentPricePerKg); assertEquals("€", Repo.filamentCurrency)
        settings["filament_price_per_kg"] = "not-a-number"; assertNull(Repo.filamentPricePerKg)
        settings["filament_price_per_kg"] = "-5"; assertNull(Repo.filamentPricePerKg)
        Repo.setFilamentPricePerKg(22.5); assertEquals(22.5, Repo.filamentPricePerKg)
        Repo.setFilamentPricePerKg(-1.0); assertNull(Repo.filamentPricePerKg)
        Repo.setFilamentPricePerKg(24.0)
        settings["filament_currency"] = "   "; assertEquals("€", Repo.filamentCurrency)
        Repo.setFilamentCurrency(" $ "); assertEquals("$", Repo.filamentCurrency)
        Repo.setFilamentCurrency("   "); assertEquals("€", Repo.filamentCurrency)
        Repo.setFilamentCurrency(null); assertEquals("€", Repo.filamentCurrency)
        val spool = Spool("sensor.ams1_tray_1", 1, "PLA Basic", "PLA", 0xFF000000, listOf(0xFF000000), 80, false, false, null, null, null)
        assertEquals(24.0, Repo.spoolPricePerKg(spool))
        settings["spool_price_${spool.entityId}"] = "bad"; assertEquals(24.0, Repo.spoolPricePerKg(spool))
        settings["spool_price_${spool.entityId}"] = "-2"; assertEquals(24.0, Repo.spoolPricePerKg(spool))
        // The spool's own price is apart from the default, so the price sheet can't save the default as an override.
        assertNull(Repo.spoolPriceOverride(spool)); assertNull(Repo.spoolPriceOverride(null))
        Repo.setSpoolPricePerKg(spool.entityId, 30.0); assertEquals(30.0, Repo.spoolPricePerKg(spool))
        assertEquals(30.0, Repo.spoolPriceOverride(spool))
        Repo.setSpoolPricePerKg(spool.entityId, 0.0); assertEquals(24.0, Repo.spoolPricePerKg(spool))
        assertEquals(24.0, Repo.spoolPricePerKg(spool.copy(entityId = "")))
        assertEquals(24.0, Repo.spoolPricePerKg(null))
        Repo.setFilamentPricePerKg(null); assertNull(Repo.spoolPricePerKg(spool))
        Repo.setTheme("dark"); Repo.logout()
        assertEquals(mapOf("theme" to "dark"), settings)
        assertTrue(secrets.isEmpty()); assertEquals(UiState(), Repo.state.value)
    }
}
