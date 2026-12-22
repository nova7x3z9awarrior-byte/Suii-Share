package com.example

import com.example.protocol.CryptoHelper
import com.example.protocol.ManifestFileItem
import com.example.protocol.ProtocolCodec
import com.example.protocol.QrPairingPayload
import com.example.protocol.TransferManifest
import com.example.protocol.TransportType
import com.example.util.FormatUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SuiiProtocolTest {

    @Test
    fun `ecdh aes gcm encrypted channel round trip and auth rejection`() {
        val token = CryptoHelper.generatePairingToken()
        val sessionId = CryptoHelper.generateSessionId()

        val clientKp = CryptoHelper.generateEcdhKeyPair()
        val serverKp = CryptoHelper.generateEcdhKeyPair()

        // Client proves token knowledge with its public key
        val clientProof = CryptoHelper.computeAuthProof(token, sessionId, clientKp.public.encoded, "client")
        val serverExpected = CryptoHelper.computeAuthProof(token, sessionId, clientKp.public.encoded, "client")
        assertTrue(CryptoHelper.constantTimeEquals(clientProof, serverExpected))

        // Wrong token must fail constant-time check
        val wrongProof = CryptoHelper.computeAuthProof("deadbeef".repeat(6), sessionId, clientKp.public.encoded, "client")
        assertFalse(CryptoHelper.constantTimeEquals(wrongProof, serverExpected))

        val clientShared = CryptoHelper.deriveSharedSecret(clientKp, serverKp.public.encoded)
        val serverShared = CryptoHelper.deriveSharedSecret(serverKp, clientKp.public.encoded)
        assertArrayEquals(clientShared, serverShared)

        val clientCipher = CryptoHelper.deriveSessionCipher(clientShared, token, sessionId, isInitiator = true)
        val serverCipher = CryptoHelper.deriveSessionCipher(serverShared, token, sessionId, isInitiator = false)

        val payload = "SUii Share offline chunk test payload".toByteArray(Charsets.UTF_8)
        val encrypted = clientCipher.encrypt(payload)
        val decrypted = serverCipher.decrypt(encrypted)
        assertArrayEquals(payload, decrypted)

        // Reverse direction works with distinct nonce prefix
        val reply = "ACK_VERIFIED".toByteArray(Charsets.UTF_8)
        val encReply = serverCipher.encrypt(reply)
        assertArrayEquals(reply, clientCipher.decrypt(encReply))
    }

    @Test
    fun `sha256 stream matches direct digest`() {
        val data = "Direct Wi-Fi transfer integrity verification payload".repeat(50).toByteArray(Charsets.UTF_8)
        val direct = CryptoHelper.sha256Bytes(data)
        val streamed = CryptoHelper.sha256Stream(ByteArrayInputStream(data), bufferSize = 64)
        assertEquals(direct, streamed)
    }

    @Test
    fun `filename sanitization strips path traversal and invalid chars`() {
        assertEquals("video.mp4", ProtocolCodec.sanitizeFileName("../../etc/video.mp4"))
        assertEquals("safe_name.pdf", ProtocolCodec.sanitizeFileName("safe:name.pdf"))
        assertTrue(ProtocolCodec.sanitizeFileName("..").startsWith("suii_file_"))
    }

    @Test
    fun `qr payload encodes and decodes both transports cleanly`() {
        val original = QrPairingPayload(
            transport = TransportType.LOCAL_HOTSPOT,
            deviceId = "abc123",
            deviceName = "Infinix HOT 50i",
            avatarId = "spark",
            sessionId = "sess99887766",
            pairingToken = CryptoHelper.generatePairingToken(),
            hostIp = "192.168.43.1",
            port = 45458,
            hotspotSsid = "AndroidShare_1234",
            hotspotPassphrase = "secretpassvalue",
        )
        val encoded = ProtocolCodec.encodeQrPayload(original)
        val decoded = ProtocolCodec.decodeQrPayload(encoded)
        assertNotNull(decoded)
        assertEquals(original, decoded)
        assertNull(ProtocolCodec.decodeQrPayload("https://example.com/not-suii"))
    }

    @Test
    fun `manifest round trip preserves metadata and total bytes`() {
        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val manifest = TransferManifest(
            sessionId = "sess_12345678",
            senderDeviceId = "device_01",
            senderName = "Sender Phone",
            senderAvatarId = "pilot",
            files = listOf(
                ManifestFileItem("1", "clip.mp4", 12_000_000L, "video/mp4", shaA, "Videos"),
                ManifestFileItem("2", "photo.jpg", 3_500_000L, "image/jpeg", shaB, "Photos"),
            ),
        )
        val encoded = ProtocolCodec.encodeManifest(manifest)
        val decoded = ProtocolCodec.decodeManifest(encoded, expectedSessionId = "sess_12345678")
        assertNotNull(decoded)
        assertEquals(2, decoded!!.files.size)
        assertEquals(15_500_000L, decoded.totalBytes)
        assertEquals("clip.mp4", decoded.files[0].name)
        assertNull(ProtocolCodec.decodeManifest(encoded, expectedSessionId = "other_session_99"))
    }

    @Test
    fun `isPrivateLocalIpv4 allows only RFC1918 host addresses`() {
        assertTrue(ProtocolCodec.isPrivateLocalIpv4("192.168.49.1"))
        assertTrue(ProtocolCodec.isPrivateLocalIpv4("192.168.43.1"))
        assertTrue(ProtocolCodec.isPrivateLocalIpv4("10.0.0.5"))
        assertTrue(ProtocolCodec.isPrivateLocalIpv4("172.16.0.1"))
        assertFalse(ProtocolCodec.isPrivateLocalIpv4("8.8.8.8"))
        assertFalse(ProtocolCodec.isPrivateLocalIpv4("127.0.0.1"))
        assertFalse(ProtocolCodec.isPrivateLocalIpv4("169.254.169.254"))
        assertFalse(ProtocolCodec.isPrivateLocalIpv4("192.168.1.255"))
        assertFalse(ProtocolCodec.isPrivateLocalIpv4("192.168.01.1"))
        assertFalse(ProtocolCodec.isPrivateLocalIpv4("192.168.1.0"))
        assertFalse(ProtocolCodec.isPrivateLocalIpv4("not-an-ip"))
    }

    @Test
    fun `qr payload rejects non-local host invalid port weak token and bad session id`() {
        val validToken = CryptoHelper.generatePairingToken()
        val valid = QrPairingPayload(
            transport = TransportType.WIFI_DIRECT,
            deviceId = "dev_1234",
            deviceName = "Receiver",
            avatarId = "pilot",
            sessionId = "sess_12345678",
            pairingToken = validToken,
            hostIp = "192.168.49.1",
            port = 45458,
        )
        assertNotNull(ProtocolCodec.decodeQrPayload(ProtocolCodec.encodeQrPayload(valid)))
        assertNull(ProtocolCodec.decodeQrPayload(ProtocolCodec.encodeQrPayload(valid.copy(hostIp = "8.8.8.8"))))
        assertNull(ProtocolCodec.decodeQrPayload(ProtocolCodec.encodeQrPayload(valid.copy(hostIp = "127.0.0.1"))))
        assertNull(ProtocolCodec.decodeQrPayload(ProtocolCodec.encodeQrPayload(valid.copy(port = 80))))
        assertNull(ProtocolCodec.decodeQrPayload(ProtocolCodec.encodeQrPayload(valid.copy(port = 70000))))
        assertNull(ProtocolCodec.decodeQrPayload(ProtocolCodec.encodeQrPayload(valid.copy(pairingToken = "short"))))
        assertNull(ProtocolCodec.decodeQrPayload(ProtocolCodec.encodeQrPayload(valid.copy(pairingToken = "z".repeat(48)))))
        assertNull(ProtocolCodec.decodeQrPayload(ProtocolCodec.encodeQrPayload(valid.copy(sessionId = "bad"))))
    }

    @Test
    fun `manifest rejects empty list negative sizes and invalid sha256`() {
        val emptyManifest = TransferManifest(
            sessionId = "sess_12345678",
            senderDeviceId = "device_01",
            senderName = "Sender",
            senderAvatarId = "pilot",
            files = emptyList(),
        )
        assertNull(ProtocolCodec.decodeManifest(ProtocolCodec.encodeManifest(emptyManifest)))

        val badShaManifest = emptyManifest.copy(
            files = listOf(ManifestFileItem("1", "a.bin", 10L, "application/octet-stream", "not_a_sha", "Files"))
        )
        assertNull(ProtocolCodec.decodeManifest(ProtocolCodec.encodeManifest(badShaManifest)))

        val negSizeJson = """
            {"v":1,"sid":"sess_12345678","did":"device_01","dn":"Sender","av":"pilot",
             "files":[{"id":"1","name":"a.bin","size":-1,"mime":"application/octet-stream","sha":"${"a".repeat(64)}","cat":"Files"}]}
        """.trimIndent()
        assertNull(ProtocolCodec.decodeManifest(negSizeJson))
    }

    @Test
    fun `filename and display text sanitization strip traversal and control characters`() {
        assertEquals("secret.mp4", ProtocolCodec.sanitizeFileName("..\\..\\secret.mp4"))
        assertTrue(ProtocolCodec.sanitizeFileName(".hidden").startsWith("suii_file_"))
        assertEquals("file_name.pdf", ProtocolCodec.sanitizeFileName("file\u0000name.pdf"))
        assertEquals("Hello World", ProtocolCodec.sanitizeDisplayText("Hello\n\r\u0007 World", 40))
        assertEquals("12345", ProtocolCodec.sanitizeDisplayText("123456789", 5))
    }

    @Test
    fun `zero-allocation encryptInto decryptInto and frame slice round trip`() {
        val token = CryptoHelper.generatePairingToken()
        val sessionId = CryptoHelper.generateSessionId()
        val cKp = CryptoHelper.generateEcdhKeyPair()
        val sKp = CryptoHelper.generateEcdhKeyPair()
        val shared = CryptoHelper.deriveSharedSecret(cKp, sKp.public.encoded)
        val serverShared = CryptoHelper.deriveSharedSecret(sKp, cKp.public.encoded)
        val cCipher = CryptoHelper.deriveSessionCipher(shared, token, sessionId, isInitiator = true)
        val sCipher = CryptoHelper.deriveSessionCipher(serverShared, token, sessionId, isInitiator = false)

        val payload = "High-speed SUii Share chunk!".repeat(512).toByteArray(Charsets.UTF_8)
        val encBuf = ByteArray(payload.size + 64)
        val decBuf = ByteArray(payload.size + 64)

        val encLen = cCipher.encryptInto(payload, 0, payload.size, encBuf)
        assertEquals(payload.size + 16, encLen)

        val baos = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(baos).use { out ->
            ProtocolCodec.writeRawFrameSlice(out, com.example.protocol.ProtocolConstants.FRAME_FILE_CHUNK, encBuf, 0, encLen)
        }

        val recvEnc = ByteArray(payload.size + 64)
        val (type, recvLen) = java.io.DataInputStream(ByteArrayInputStream(baos.toByteArray())).use { input ->
            ProtocolCodec.readRawFrameInto(input, recvEnc)
        }
        assertEquals(com.example.protocol.ProtocolConstants.FRAME_FILE_CHUNK, type)
        assertEquals(encLen, recvLen)

        val decLen = sCipher.decryptInto(recvEnc, 0, recvLen, decBuf)
        assertEquals(payload.size, decLen)
        assertArrayEquals(payload, decBuf.copyOfRange(0, decLen))
    }

    @Test
    fun `manifest streamHash flag round trips cleanly`() {
        val manifest = TransferManifest(
            sessionId = "sess_stream_123",
            senderDeviceId = "dev_01",
            senderName = "Sender",
            senderAvatarId = "spark",
            files = listOf(ManifestFileItem("1", "movie.mp4", 500_000_000L, "video/mp4", "", "Videos")),
            streamHash = true,
        )
        val decoded = ProtocolCodec.decodeManifest(ProtocolCodec.encodeManifest(manifest), expectedSessionId = "sess_stream_123")
        assertNotNull(decoded)
        assertTrue(decoded!!.streamHash)
        assertEquals("movie.mp4", decoded.files[0].name)
    }

    @Test
    fun `split apk app emits individual accurately sized manifest items and standalone apk keeps sourceUri`() {
        val tempDir = java.nio.file.Files.createTempDirectory("suii_apk_test").toFile()
        try {
            val baseApk = java.io.File(tempDir, "base.apk").apply { writeBytes(ByteArray(1234)) }
            val splitApk = java.io.File(tempDir, "split_config.arm64_v8a.apk").apply { writeBytes(ByteArray(567)) }

            val splitApp = com.example.data.media.InstalledAppItem(
                packageName = "com.test.app",
                label = "Test App",
                versionName = "1.0",
                apkPath = baseApk.absolutePath,
                splitApkCount = 1,
                sizeBytes = 1234L + 567L,
                isInstalled = true,
                splitApkPaths = listOf(splitApk.absolutePath),
            )
            val items = splitApp.toManifestItems()
            assertEquals(2, items.size)
            assertEquals(1234L, items[0].sizeBytes)
            assertEquals(567L, items[1].sizeBytes)
            assertEquals("Test_App_base.apk", items[0].name)

            val standalone = com.example.data.media.InstalledAppItem(
                packageName = "dl_42",
                label = "MyApp",
                versionName = "APK package",
                apkPath = "",
                splitApkCount = 0,
                sizeBytes = 8888L,
                isInstalled = false,
                sourceUri = "content://media/external/downloads/42",
            )
            val standaloneItems = standalone.toManifestItems()
            assertEquals(1, standaloneItems.size)
            assertEquals("content://media/external/downloads/42", standaloneItems[0].sourceUri)
            assertNull(standaloneItems[0].localPath)
            assertEquals("MyApp.apk", standaloneItems[0].name)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `user profile enables background keep alive by default`() {
        val profile = com.example.data.local.UserProfile(
            deviceId = "dev_1",
            displayName = "Phone",
            avatarId = "pilot",
        )
        assertTrue(profile.keepAliveInBackground)
    }

    @Test
    fun `format utils produce readable sizes durations and eta`() {
        assertEquals("512 B", FormatUtils.formatBytes(512))
        assertEquals("2.0 KB", FormatUtils.formatBytes(2048))
        assertEquals("1.5 MB", FormatUtils.formatBytes(1_572_864))
        assertEquals("01:05".removePrefix("0"), FormatUtils.formatDuration(65_000L))
        assertEquals("1m 5s", FormatUtils.formatEta(65))
    }
}
