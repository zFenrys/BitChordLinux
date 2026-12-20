/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop.connect

import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class OfficialConnectPairedPhone(
    val id: String,
    val name: String,
    val platform: String = "android",
    val form: String = "phone",
    /** Base64 pairing key. This file is the secret: keep its permissions at 600. */
    val key: String,
    val pairedAt: Long = 0L,
    val host: String? = null,
    val port: Int? = null,
) {
    fun keyBytes(): ByteArray = Base64.getDecoder().decode(key)
}

@Serializable
data class OfficialConnectStored(
    val deviceId: String? = null,
    val deviceName: String? = null,
    /** Official Connect master toggle. Off means no discovery or new sessions. */
    val enabled: Boolean = true,
    /** How phones show this computer: laptop or desktop (Hello form factor). */
    val deviceForm: String = "desktop",
    val phones: List<OfficialConnectPairedPhone> = emptyList(),
)

data class OfficialConnectOwnIdentity(
    val id: String,
    val name: String,
    val platform: String = "linux",
    val form: String = "desktop",
    val app: String = "BitChordLinux",
)

/**
 * Local store for this computer's Connect identity and paired phones.
 *
 * Limit, declared: on Linux the pairing keys live in this JSON file protected
 * only by filesystem permissions (directory 700, file 600 where POSIX
 * permissions are supported), not by KWallet/Secret Service. Anyone who can
 * read the file as this user can impersonate this computer to a paired phone.
 */
class OfficialConnectStore(private val file: Path) {
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /** Existing contents, or null when nothing has been stored yet. Never creates the file. */
    fun peek(): OfficialConnectStored? = synchronized(lock) {
        if (!Files.isRegularFile(file)) return null
        json.decodeFromString(OfficialConnectStored.serializer(), Files.readString(file))
    }

    /** Loads the store, creating and persisting this computer's identity on first use. */
    fun ensureIdentity(): Pair<OfficialConnectStored, OfficialConnectOwnIdentity> = synchronized(lock) {
        ensureIdentityLocked()
    }

    /**
     * Persists Connect preferences without touching paired phones or keys.
     * Null arguments keep the current value.
     */
    fun updatePreferences(
        enabled: Boolean? = null,
        deviceName: String? = null,
        deviceForm: String? = null,
    ): Pair<OfficialConnectStored, OfficialConnectOwnIdentity> = synchronized(lock) {
        val (current, _) = ensureIdentityLocked()
        val updated = current.copy(
            enabled = enabled ?: current.enabled,
            deviceName = deviceName?.trim()?.take(64)?.takeIf { it.isNotBlank() }
                ?: current.deviceName,
            deviceForm = deviceForm?.let(::normalizeForm) ?: normalizeForm(current.deviceForm),
        )
        if (updated != current) saveLocked(updated)
        updated to ownIdentity(updated)
    }

    private fun ensureIdentityLocked(): Pair<OfficialConnectStored, OfficialConnectOwnIdentity> {
        val existing = peekLocked()
        val stored = if (existing?.deviceId.isNullOrBlank()) {
            (existing ?: OfficialConnectStored()).copy(
                deviceId = OfficialConnectCrypto.randomId(),
                deviceName = existing?.deviceName?.trim()?.takeIf { it.isNotBlank() }
                    ?: defaultDeviceName(),
                deviceForm = normalizeForm(existing?.deviceForm),
            ).also(::saveLocked)
        } else {
            existing
        }
        return stored to ownIdentity(stored)
    }

    private fun ownIdentity(stored: OfficialConnectStored): OfficialConnectOwnIdentity =
        OfficialConnectOwnIdentity(
            id = stored.deviceId!!,
            name = stored.deviceName?.trim()?.takeIf { it.isNotBlank() } ?: defaultDeviceName(),
            form = normalizeForm(stored.deviceForm),
        )

    fun phone(id: String): OfficialConnectPairedPhone? =
        peek()?.phones?.firstOrNull { it.id == id }

    fun savePaired(phone: OfficialConnectPairedPhone): OfficialConnectStored = synchronized(lock) {
        val current = peekLocked() ?: OfficialConnectStored()
        val updated = current.copy(
            phones = current.phones.filter { it.id != phone.id } + phone,
        )
        saveLocked(updated)
        updated
    }

    fun updateAddress(id: String, name: String, host: String, port: Int): OfficialConnectStored? =
        synchronized(lock) {
            val current = peekLocked() ?: return null
            if (current.phones.none { it.id == id }) return current
            val updated = current.copy(
                phones = current.phones.map { phone ->
                    if (phone.id == id) phone.copy(name = name, host = host, port = port) else phone
                },
            )
            saveLocked(updated)
            updated
        }

    fun forget(id: String): OfficialConnectStored? = synchronized(lock) {
        val current = peekLocked() ?: return null
        val updated = current.copy(phones = current.phones.filter { it.id != id })
        saveLocked(updated)
        updated
    }

    private fun peekLocked(): OfficialConnectStored? {
        if (!Files.isRegularFile(file)) return null
        return json.decodeFromString(OfficialConnectStored.serializer(), Files.readString(file))
    }

    private fun saveLocked(stored: OfficialConnectStored) {
        val parent = file.toAbsolutePath().parent
        Files.createDirectories(parent)
        restrict(parent, directory = true)
        val temp = Files.createTempFile(parent, ".official-connect-", ".tmp")
        try {
            Files.writeString(temp, json.encodeToString(stored) + "\n")
            restrict(temp, directory = false)
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
            restrict(file, directory = false)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun restrict(path: Path, directory: Boolean) {
        runCatching {
            val permissions = if (directory) {
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                )
            } else {
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
            }
            Files.setPosixFilePermissions(path, permissions)
        }
    }

    companion object {
        fun normalizeForm(form: String?): String =
            if (form?.trim()?.lowercase() == "laptop") "laptop" else "desktop"

        fun defaultDeviceName(): String {
            val hostname = runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
                ?.substringBefore('.')
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            return hostname ?: "BitChordLinux"
        }
    }
}
