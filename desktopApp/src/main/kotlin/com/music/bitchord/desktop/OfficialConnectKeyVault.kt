/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop

import com.music.bitchord.desktop.connect.OfficialConnectKeyVault

/**
 * Pairing-key custody over the platform secret store (Secret Service /
 * KWallet on KDE, gnome-keyring elsewhere), reusing the D-Bus client the
 * app already ships for account credentials. No new dependency.
 *
 * Every operation is best-effort: when no secret store answers, the
 * Connect store keeps the key in its 600-permissions file instead.
 * Keys are never logged here or by the caller.
 */
internal object DesktopOfficialConnectKeyVault : OfficialConnectKeyVault {

    private fun attributes(phoneId: String): Map<String, String> = mapOf(
        "application" to "bitchordlinux",
        "service" to "official-connect",
        "phone-id" to phoneId,
    )

    override fun get(phoneId: String): String? =
        DesktopSecretStore.lookup(attributes(phoneId))
            ?.toString(Charsets.UTF_8)
            ?.takeIf { it.isNotBlank() }

    override fun put(phoneId: String, keyBase64: String): Boolean =
        DesktopSecretStore.store(
            label = "BitChord Connect pairing key",
            attributes = attributes(phoneId),
            secret = keyBase64.toByteArray(Charsets.UTF_8),
        )

    override fun remove(phoneId: String): Boolean =
        DesktopSecretStore.remove(attributes(phoneId))
}
