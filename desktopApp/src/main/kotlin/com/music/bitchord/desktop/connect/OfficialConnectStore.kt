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
    /**
     * Base64 pairing key, only when it lives in the file fallback.
     * Empty when [keyInVault] is true: the key is in Secret Service /
     * KWallet and is resolved by [OfficialConnectStore.phone].
     */
    val key: String = "",
    /** True when the pairing key is held by the platform secret store. */
    val keyInVault: Boolean = false,
    val pairedAt: Long = 0L,
    val host: String? = null,
    val port: Int? = null,
) {
    fun keyBytes(): ByteArray {
        require(key.isNotBlank()) { "pairing key is not available (secret store locked or missing)" }
        return Base64.getDecoder().decode(key)
    }
}

@Serializable
data class OfficialConnectStored(
    val deviceId: String? = null,
    val deviceName: String? = null,
    /** Official Connect master toggle. Off means no discovery or new sessions. */
    val enabled: Boolean = true,
    /** How phones show this computer: laptop or desktop (Hello form factor). */
    val deviceForm: String = "desktop",
    /**
     * This computer is the speaker by default: when a session is
     * established and the phone is playing, playback moves here once and
     * the phone stays a remote. An explicit Play on phone / Release in
     * that session is respected until the next connection.
     */
    val playHereByDefault: Boolean = true,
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
 * Where pairing keys are kept when the platform has a real secret store.
 * Implemented outside this package over Secret Service / KWallet (D-Bus);
 * every call may fail or be unavailable, and the store then falls back to
 * the 600-permissions file without losing the pairing.
 */
interface OfficialConnectKeyVault {
    /** Base64 pairing key for [phoneId], or null when absent/unavailable. */
    fun get(phoneId: String): String?

    /** Stores [keyBase64] for [phoneId]; true only when it was accepted. */
    fun put(phoneId: String, keyBase64: String): Boolean

    /** Removes the key for [phoneId]; true when nothing is left behind. */
    fun remove(phoneId: String): Boolean
}

/**
 * Local store for this computer's Connect identity and paired phones.
 *
 * Pairing keys go to the platform secret store (Secret Service / KWallet
 * via [vault]) whenever it accepts them, verified by reading them back;
 * the JSON file then holds no key at all. Existing file keys are migrated
 * once, on first load after the upgrade, and only removed from the file
 * after the vault copy verifies. When no secret store is available the
 * key stays in this file, protected by permissions (directory 700, file
 * 600 where POSIX permissions are supported): anyone who can read the
 * file as this user can impersonate this computer to a paired phone.
 * Keys are never logged.
 */
class OfficialConnectStore(
    private val file: Path,
    private val vault: OfficialConnectKeyVault? = null,
) {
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
        playHereByDefault: Boolean? = null,
    ): Pair<OfficialConnectStored, OfficialConnectOwnIdentity> = synchronized(lock) {
        // Saving a preference (including turning Connect off) must never
        // prompt for the wallet: key migration waits for actual use.
        val (current, _) = ensureIdentityLocked(migrateKeys = false)
        val updated = current.copy(
            enabled = enabled ?: current.enabled,
            deviceName = deviceName?.trim()?.take(64)?.takeIf { it.isNotBlank() }
                ?: current.deviceName,
            deviceForm = deviceForm?.let(::normalizeForm) ?: normalizeForm(current.deviceForm),
            playHereByDefault = playHereByDefault ?: current.playHereByDefault,
        )
        if (updated != current) saveLocked(updated)
        updated to ownIdentity(updated)
    }

    private fun ensureIdentityLocked(
        migrateKeys: Boolean = true,
    ): Pair<OfficialConnectStored, OfficialConnectOwnIdentity> {
        val existing = peekLocked()
        val base = if (existing?.deviceId.isNullOrBlank()) {
            (existing ?: OfficialConnectStored()).copy(
                deviceId = OfficialConnectCrypto.randomId(),
                deviceName = existing?.deviceName?.trim()?.takeIf { it.isNotBlank() }
                    ?: defaultDeviceName(),
                deviceForm = normalizeForm(existing?.deviceForm),
            ).also(::saveLocked)
        } else {
            existing
        }
        val stored = if (migrateKeys) migrateKeysLocked(base) else base
        return stored to ownIdentity(stored)
    }

    /**
     * One-time move of file-held pairing keys into the secret store.
     * A key leaves the file only after the vault copy reads back equal;
     * any failure keeps the file copy, so a pairing is never lost to a
     * locked or absent wallet. Already-migrated phones are untouched.
     */
    private fun migrateKeysLocked(stored: OfficialConnectStored): OfficialConnectStored {
        val vault = vault ?: return stored
        if (stored.phones.none { it.key.isNotBlank() }) return stored
        var changed = false
        val phones = stored.phones.map { phone ->
            if (phone.key.isBlank()) {
                phone
            } else if (vaultPutVerified(vault, phone.id, phone.key)) {
                changed = true
                phone.copy(key = "", keyInVault = true)
            } else {
                phone
            }
        }
        if (!changed) return stored
        val updated = stored.copy(phones = phones)
        saveLocked(updated)
        return updated
    }

    private fun vaultPutVerified(vault: OfficialConnectKeyVault, phoneId: String, key: String): Boolean =
        runCatching { vault.put(phoneId, key) && vault.get(phoneId) == key }.getOrDefault(false)

    /** Human-readable custody for diagnostics; never includes a key. */
    fun custodyDescription(stored: OfficialConnectStored? = peek()): String = when {
        stored == null || stored.phones.isEmpty() ->
            "No paired phone yet. Pairing keys go to KWallet/Secret Service when available, " +
                "otherwise to official-connect.json with 600 permissions."
        stored.phones.all { it.keyInVault && it.key.isBlank() } ->
            "Pairing keys are stored in KWallet/Secret Service, not in official-connect.json."
        stored.phones.any { it.keyInVault } ->
            "Some pairing keys are in KWallet/Secret Service; the rest are in " +
                "official-connect.json with 600 permissions (secret store unavailable for them)."
        else ->
            "Pairing keys are stored in official-connect.json with 600 permissions " +
                "(KWallet/Secret Service was unavailable)."
    }

    private fun ownIdentity(stored: OfficialConnectStored): OfficialConnectOwnIdentity =
        OfficialConnectOwnIdentity(
            id = stored.deviceId!!,
            name = stored.deviceName?.trim()?.takeIf { it.isNotBlank() } ?: defaultDeviceName(),
            form = normalizeForm(stored.deviceForm),
        )

    /**
     * The paired phone with its pairing key resolved: from the file when
     * it still lives there (migrating it to the vault on the way), from
     * the vault when it was migrated. A blank key means the secret store
     * could not provide it right now; the pairing itself is kept.
     */
    fun phone(id: String): OfficialConnectPairedPhone? = synchronized(lock) {
        val stored = peekLocked() ?: return@synchronized null
        val phone = stored.phones.firstOrNull { it.id == id } ?: return@synchronized null
        when {
            phone.key.isNotBlank() -> {
                migrateKeysLocked(stored)
                val migrated = peekLocked()?.phones?.firstOrNull { it.id == id }
                if (migrated?.keyInVault == true) {
                    migrated.copy(key = phone.key)
                } else {
                    phone
                }
            }
            phone.keyInVault -> phone.copy(
                key = vault?.let { runCatching { it.get(id) }.getOrNull() }.orEmpty(),
            )
            else -> phone
        }
    }

    fun savePaired(phone: OfficialConnectPairedPhone): OfficialConnectStored = synchronized(lock) {
        val current = peekLocked() ?: OfficialConnectStored()
        // Vault first, verified; the file only ever holds the key when
        // the secret store refused or is absent.
        val storedPhone = if (phone.key.isNotBlank() && vault != null &&
            vaultPutVerified(vault, phone.id, phone.key)
        ) {
            phone.copy(key = "", keyInVault = true)
        } else {
            phone.copy(keyInVault = false)
        }
        val updated = current.copy(
            phones = current.phones.filter { it.id != phone.id } + storedPhone,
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
        // Best effort in the vault too: a forgotten phone must not leave
        // its key behind. If the wallet is locked the entry can remain
        // there, unreachable without this pairing, and is overwritten if
        // the same phone ever pairs again.
        vault?.let { runCatching { it.remove(id) } }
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
        // Create the temp file owner-only from the start: the pairing key
        // must never sit in a world-readable file, even briefly.
        val temp = runCatching {
            Files.createTempFile(
                parent, ".official-connect-", ".tmp",
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                    ),
                ),
            )
        }.getOrElse { Files.createTempFile(parent, ".official-connect-", ".tmp") }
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
