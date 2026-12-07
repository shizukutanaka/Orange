package com.orange.apple

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStore
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import javax.crypto.SecretKey

/**
 * Tests for SaltVault's fallback path.
 *
 * NOTE: a pure-JVM test host has no AndroidKeyStore, so most of these tests
 * exercise the graceful-degradation (plaintext fallback) branch. The redundant
 * encrypted-copy test below registers a minimal in-memory JCA provider named
 * AndroidKeyStore; cipher operations still use the platform's real AES-GCM.
 * What we CAN guarantee in JVM:
 *   - a salt is always produced
 *   - it is stable within an install (same prefs → same salt)
 *   - it differs across installs (different prefs → different salt)
 *   - it is a 32-hex-char (128-bit) value
 */
class SaltVaultTest {

    @Test fun salt_is_produced() {
        val p = FakePrefs()
        val s = SaltVault.salt(p)
        assertTrue("salt empty", s.isNotEmpty())
    }

    @Test fun salt_is_128_bit_hex() {
        val p = FakePrefs()
        val s = SaltVault.salt(p)
        assertEquals("expected 16 bytes = 32 hex chars", 32, s.length)
        assertTrue("not hex", s.all { it in "0123456789abcdef" })
    }

    @Test fun salt_is_stable_within_install() {
        val p = FakePrefs()
        assertEquals(SaltVault.salt(p), SaltVault.salt(p))
    }

    @Test fun salt_differs_across_installs() {
        val a = FakePrefs()
        val b = FakePrefs()
        assertNotEquals(SaltVault.salt(a), SaltVault.salt(b))
    }

    @Test fun salt_survives_repeated_reads() {
        val p = FakePrefs()
        val first = SaltVault.salt(p)
        repeat(5) { assertEquals(first, SaltVault.salt(p)) }
    }

    @Test fun encrypted_salt_survives_corruption_of_either_copy() {
        withFakeAndroidKeyStore {
            val primaryDamaged = FakePrefs()
            val originalPrimarySalt = SaltVault.salt(primaryDamaged)
            val originalPrimaryHash = SpamCache.hash(primaryDamaged, "09012345678")
            assertNotNull(primaryDamaged.getString("spam_salt_enc", null))
            assertNull(primaryDamaged.getString("spam_salt", null))
            primaryDamaged.edit().putString(
                "spam_salt_enc",
                corruptBase64(primaryDamaged.getString("spam_salt_enc", "")!!)
            ).apply()
            assertEquals(originalPrimarySalt, SaltVault.salt(primaryDamaged))
            assertEquals(originalPrimaryHash, SpamCache.hash(primaryDamaged, "09012345678"))

            val backupDamaged = FakePrefs()
            val originalBackupSalt = SaltVault.salt(backupDamaged)
            val originalBackupHash = SpamCache.hash(backupDamaged, "09012345678")
            assertNotNull(backupDamaged.getString("spam_salt_enc_backup", null))
            backupDamaged.edit().putString(
                "spam_salt_enc_backup",
                corruptBase64(backupDamaged.getString("spam_salt_enc_backup", "")!!)
            ).apply()
            assertEquals(originalBackupSalt, SaltVault.salt(backupDamaged))
            assertEquals(originalBackupHash, SpamCache.hash(backupDamaged, "09012345678"))
        }
    }

    private fun corruptBase64(value: String): String {
        val i = value.length / 2
        val replacement = if (value[i] == 'A') 'B' else 'A'
        return value.substring(0, i) + replacement + value.substring(i + 1)
    }

    private fun withFakeAndroidKeyStore(block: () -> Unit) {
        val provider = SaltVaultTestKeyStoreProvider()
        Security.addProvider(provider)
        try {
            block()
        } finally {
            Security.removeProvider(provider.name)
        }
    }
}

private object SaltVaultTestKey {
    val bytes: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
}

class SaltVaultTestSecretKey : SecretKey {
    override fun getAlgorithm(): String = "AES"
    override fun getFormat(): String = "RAW"
    override fun getEncoded(): ByteArray = SaltVaultTestKey.bytes.copyOf()
}

class SaltVaultTestKeyStoreSpi : java.security.KeyStoreSpi() {
    override fun engineGetEntry(alias: String?, protection: KeyStore.ProtectionParameter?): KeyStore.Entry? =
        if (alias == "orange_salt_key") KeyStore.SecretKeyEntry(SaltVaultTestSecretKey()) else null
    override fun engineLoad(stream: java.io.InputStream?, password: CharArray?) {}
    override fun engineGetKey(alias: String?, password: CharArray?): java.security.Key? = null
    override fun engineGetCertificateChain(alias: String?): Array<java.security.cert.Certificate>? = null
    override fun engineGetCertificate(alias: String?): java.security.cert.Certificate? = null
    override fun engineGetCreationDate(alias: String?): java.util.Date = java.util.Date(0)
    override fun engineSetKeyEntry(alias: String?, key: java.security.Key?, password: CharArray?, chain: Array<out java.security.cert.Certificate>?) {}
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out java.security.cert.Certificate>?) {}
    override fun engineSetCertificateEntry(alias: String?, cert: java.security.cert.Certificate?) {}
    override fun engineDeleteEntry(alias: String?) {}
    override fun engineAliases(): java.util.Enumeration<String> = java.util.Collections.enumeration(listOf("orange_salt_key"))
    override fun engineContainsAlias(alias: String?): Boolean = alias == "orange_salt_key"
    override fun engineSize(): Int = 1
    override fun engineIsKeyEntry(alias: String?): Boolean = alias == "orange_salt_key"
    override fun engineIsCertificateEntry(alias: String?): Boolean = false
    override fun engineGetCertificateAlias(cert: java.security.cert.Certificate?): String? = null
    override fun engineStore(stream: java.io.OutputStream?, password: CharArray?) {}
}

private class SaltVaultTestKeyStoreProvider : Provider("AndroidKeyStore", "1.0", "SaltVault test provider") {
    init {
        putService(object : Provider.Service(
            this, "KeyStore", "AndroidKeyStore", SaltVaultTestKeyStoreSpi::class.java.name, null, null
        ) {
            override fun newInstance(param: Any?): Any = SaltVaultTestKeyStoreSpi()
        })
    }
}
