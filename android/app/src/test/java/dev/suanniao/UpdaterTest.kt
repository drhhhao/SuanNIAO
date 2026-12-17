package dev.suanniao

import android.content.pm.PackageInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.security.KeyPairGenerator
import java.security.Signature

class UpdaterTest {
    private val goodSha = "0123456789abcdef".repeat(4)

    @Test
    fun parseValidManifestWithPartsAndLite() {
        val json = """
            {
              "schema": 1,
              "page": "https://github.com/drhhhao/SuanNIAO/releases/tag/v1.0.0",
              "mirror": "https://gitee.com/drhhhao_0/SuanNIAO/releases/download/v1.0.0/",
              "notes": ["统一修复"],
              "android": {
                "version": "1.0.0",
                "code": 40,
                "file": "SuanNIAO-Android-1.0.0.apk",
                "url": "https://github.com/drhhhao/SuanNIAO/releases/download/v1.0.0/SuanNIAO-Android-1.0.0.apk",
                "size": 1000,
                "sha256": "$goodSha",
                "parts": [
                  {"file": "part.aa", "size": 400},
                  {"file": "part.ab", "size": 600}
                ],
                "lite": {
                  "file": "SuanNIAO-Android-1.0.0-lite.apk",
                  "url": "https://github.com/drhhhao/SuanNIAO/releases/download/v1.0.0/SuanNIAO-Android-1.0.0-lite.apk",
                  "size": 500,
                  "sha256": "$goodSha",
                  "model": {"name": "x-asr-480ms", "size": 200}
                }
              }
            }
        """.trimIndent()
        val info = Updater.parse(json)
        assertEquals("1.0.0", info.version)
        assertEquals(40, info.code)
        assertEquals(2, info.parts.size)
        assertNotNull(info.lite)
        assertEquals("x-asr-480ms", info.lite!!.needs!!.name)
    }

    @Test
    fun parseRejectsBadSchemaAndMissingSha() {
        assertThrows(Updater.Failure::class.java) {
            Updater.parse("""{"schema": 2, "android": {}}""")
        }
        assertThrows(Updater.Failure::class.java) {
            Updater.parse("""{"schema": 0, "android": {}}""")
        }
        assertThrows(Updater.Failure::class.java) {
            Updater.parse(
                """{"schema":1,"android":{"version":"1.0","code":1,"url":"https://github.com/a.apk","size":10,"sha256":"bad"}}"""
            )
        }
    }

    @Test
    fun allowedUrlAndRangeHeader() {
        assertTrue(Updater.allowedUrl(URL("https://github.com/drhhhao/SuanNIAO/releases"), false))
        assertTrue(Updater.allowedUrl(URL("https://foruda.gitee.com/file.apk"), false))
        assertFalse(Updater.allowedUrl(URL("http://github.com/file.apk"), false))
        assertFalse(Updater.allowedUrl(URL("https://evil.com/file.apk"), false))
        assertEquals(512L, Updater.rangeStartHeader("bytes 512-1023/2048"))
        assertEquals(-1L, Updater.rangeStartHeader(null))
    }

    @Test
    fun sameSignerFailsClosedWhenSigningInfoUnavailable() {
        val emptyInfo = PackageInfo()
        assertFalse(Updater.sameSignerCheck(null, emptyInfo))
        assertFalse(Updater.sameSignerCheck(emptyInfo, null))
        assertFalse(Updater.sameSignerCheck(emptyInfo, emptyInfo))
    }

    @Test
    fun ed25519VerifiesRfc8032VectorsAndJavaSignatures() {
        // RFC 8032 §7.1 test vector 1 (empty message)
        val pk1 = Updater.hexBytes("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val sig1 = Updater.hexBytes(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        )
        assertTrue(Updater.verifyEd25519(pk1, ByteArray(0), sig1))
        assertFalse(Updater.verifyEd25519(pk1, byteArrayOf('x'.code.toByte()), sig1))
        assertFalse(Updater.verifyEd25519(Updater.UPDATE_PUBLIC_KEY, ByteArray(0), sig1))
        assertFalse(Updater.verifyEd25519(pk1, ByteArray(0), sig1.copyOf(63)))

        // RFC 8032 §7.1 test vector 2 (1-byte message 0x72)
        val pk2 = Updater.hexBytes("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
        val sig2 = Updater.hexBytes(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        )
        assertTrue(Updater.verifyEd25519(pk2, byteArrayOf(0x72), sig2))
        assertFalse(Updater.verifyEd25519(pk2, byteArrayOf(0x73), sig2))

        // Cross-check against Java 17 Ed25519 signer on a realistic latest.json payload
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        val spki = kp.public.encoded // X.509 SPKI: 12-byte header + 32-byte raw public key
        val rawPub = spki.copyOfRange(spki.size - 32, spki.size)
        val msg = """{"schema":1,"android":{"version":"0.9.22","code":37}}""".toByteArray(Charsets.UTF_8)
        val sig = Signature.getInstance("Ed25519").apply {
            initSign(kp.private)
            update(msg)
        }.sign()
        assertTrue(Updater.verifyEd25519(rawPub, msg, sig))
        val flipped = sig.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFalse(Updater.verifyEd25519(rawPub, msg, flipped))
    }
}
