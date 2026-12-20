package com.music.bitchord.desktop.connect

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficialConnectPreferencesTest {

    @Test
    fun preferencesPersistWithoutTouchingIdentityOrPhones() {
        val dir = Files.createTempDirectory("official-connect-preferences")
        val file = dir.resolve("official-connect.json")
        val store = OfficialConnectStore(file)
        val (initial, own) = store.ensureIdentity()
        assertTrue(initial.enabled)
        assertEquals("desktop", own.form)

        store.savePaired(
            OfficialConnectPairedPhone(
                id = "phone-1",
                name = "S23 Ultra",
                key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                host = "192.168.1.42",
                port = 47231,
            ),
        )
        val (updated, updatedOwn) = store.updatePreferences(
            enabled = false,
            deviceName = "  fedorahyprluna  ",
            deviceForm = "laptop",
        )

        assertFalse(updated.enabled)
        assertEquals("fedorahyprluna", updatedOwn.name)
        assertEquals("laptop", updatedOwn.form)
        assertEquals(own.id, updatedOwn.id)
        assertEquals(1, updated.phones.size)

        val reloaded = OfficialConnectStore(file)
        val (stored, reloadedOwn) = reloaded.ensureIdentity()
        assertFalse(stored.enabled)
        assertEquals("fedorahyprluna", reloadedOwn.name)
        assertEquals("laptop", reloadedOwn.form)
        assertEquals("phone-1", reloaded.phone("phone-1")?.id)
    }

    @Test
    fun oldStoreWithoutPreferencesDefaultsToEnabledDesktop() {
        val dir = Files.createTempDirectory("official-connect-old-store")
        val file = dir.resolve("official-connect.json")
        Files.writeString(
            file,
            """{"deviceId":"pc-1","deviceName":"Fedora","phones":[]}""",
        )

        val (stored, own) = OfficialConnectStore(file).ensureIdentity()

        assertTrue(stored.enabled)
        assertEquals("desktop", stored.deviceForm)
        assertEquals("desktop", own.form)
    }

    @Test
    fun unknownFormFallsBackToDesktop() {
        assertEquals("laptop", OfficialConnectStore.normalizeForm(" Laptop "))
        assertEquals("desktop", OfficialConnectStore.normalizeForm("phone"))
        assertEquals("desktop", OfficialConnectStore.normalizeForm(null))
    }
}
