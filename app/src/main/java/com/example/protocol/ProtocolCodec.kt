package com.example.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Reflection-free org.json codec for SUii Share protocol v1 payloads and bounded binary framing.
 * Enforces strict input validation for IPs, ports, tokens, session IDs, filenames, and manifest sizes.
 */
object ProtocolCodec {

    private const val MAX_MANIFEST_FILES = 500
    private val HEX_TOKEN_REGEX = Regex("^[0-9a-fA-F]{32,128}$")
    private val SESSION_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")
    private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val ALLOWED_AVATARS = setOf("pilot", "spark", "wave")

    fun encodeQrPayload(payload: QrPairingPayload): String {
        return JSONObject().apply {
            put("app", "suii_share")
            put("v", payload.version)
            put("t", payload.transport.wireValue)
            put("did", sanitizeIdentifier(payload.deviceId, 32))
            put("dn", sanitizeDisplayText(payload.deviceName, 32))
            put("av", if (payload.avatarId in ALLOWED_AVATARS) payload.avatarId else "pilot")
            put("sid", payload.sessionId)
            put("tok", payload.pairingToken)
            put("ip", payload.hostIp)
            put("p", payload.port)
            payload.hotspotSsid?.let { put("ssid", sanitizeDisplayText(it, 32)) }
            payload.hotspotPassphrase?.let { put("pw", it.take(64)) }
        }.toString()
    }

    fun decodeQrPayload(raw: String): QrPairingPayload? {
        if (raw.length > 4096) return null
        return runCatching {
            val json = JSONObject(raw.trim())
            if (json.optString("app") != "suii_share") return null
            val version = json.optInt("v", -1)
            if (version != ProtocolConstants.PROTOCOL_VERSION) return null

            val token = json.getString("tok").trim()
            val sessionId = json.getString("sid").trim()
            val hostIp = json.getString("ip").trim()
            val port = json.optInt("p", ProtocolConstants.DEFAULT_PORT)
            val deviceId = json.getString("did").trim()

            if (!HEX_TOKEN_REGEX.matches(token)) return null
            if (!SESSION_ID_REGEX.matches(sessionId)) return null
            if (!isPrivateLocalIpv4(hostIp)) return null
            if (port !in 1024..65535) return null
            if (deviceId.isBlank()) return null

            val avatar = json.optString("av", "pilot").let { if (it in ALLOWED_AVATARS) it else "pilot" }
            val ssid = if (json.has("ssid") && !json.isNull("ssid")) {
                json.optString("ssid").trim().take(32).ifBlank { null }
            } else null
            val pw = if (json.has("pw") && !json.isNull("pw")) {
                json.optString("pw").take(64).ifBlank { null }
            } else null

            QrPairingPayload(
                version = version,
                transport = TransportType.fromWire(json.optString("t", "wifi_direct")),
                deviceId = sanitizeIdentifier(deviceId, 32),
                deviceName = sanitizeDisplayText(json.optString("dn", "SUii Peer"), 32),
                avatarId = avatar,
                sessionId = sessionId,
                pairingToken = token.lowercase(),
                hostIp = hostIp,
                port = port,
                hotspotSsid = ssid,
                hotspotPassphrase = pw,
            )
        }.getOrNull()
    }

    /**
     * Strictly allows only private/link-local RFC 1918 IPv4 addresses used by Wi-Fi Direct
     * (192.168.49.x), Local-Only Hotspot (192.168.43.x / 192.168.x.x / 172.16-31.x.x / 10.x.x.x).
     * Blocks public internet IPs, loopback, multicast, and malformed addresses.
     */
    fun isPrivateLocalIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0..3) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return false
            val value = part.toIntOrNull() ?: return false
            if (value !in 0..255) return false
            if (part.length > 1 && part.startsWith('0')) return false
            octets[i] = value
        }
        val a = octets[0]
        val b = octets[1]
        val d = octets[3]
        if (d == 0 || d == 255) return false
        return (a == 10) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }

    fun isValidSha256(hex: String): Boolean = SHA256_REGEX.matches(hex.trim())

    fun encodeManifest(manifest: TransferManifest): String {
        val arr = JSONArray()
        for (file in manifest.files.take(MAX_MANIFEST_FILES)) {
            arr.put(
                JSONObject().apply {
                    put("id", sanitizeIdentifier(file.id, 64))
                    put("name", sanitizeFileName(file.name))
                    put("size", file.sizeBytes.coerceAtLeast(0L))
                    put("mime", sanitizeMimeType(file.mimeType))
                    put("sha", file.sha256.lowercase())
                    put("cat", sanitizeDisplayText(file.relativeCategory, 24))
                }
            )
        }
        return JSONObject().apply {
            put("v", manifest.protocolVersion)
            put("sid", manifest.sessionId)
            put("did", sanitizeIdentifier(manifest.senderDeviceId, 32))
            put("dn", sanitizeDisplayText(manifest.senderName, 32))
            put("av", if (manifest.senderAvatarId in ALLOWED_AVATARS) manifest.senderAvatarId else "pilot")
            if (manifest.streamHash) put("sh", true)
            put("files", arr)
        }.toString()
    }

    fun decodeManifest(raw: String, expectedSessionId: String? = null): TransferManifest? {
        if (raw.length > ProtocolConstants.MAX_CONTROL_FRAME_BYTES) return null
        return runCatching {
            val json = JSONObject(raw)
            val version = json.optInt("v", -1)
            if (version != ProtocolConstants.PROTOCOL_VERSION) return null
            val sid = json.getString("sid").trim()
            if (!SESSION_ID_REGEX.matches(sid)) return null
            if (expectedSessionId != null && sid != expectedSessionId) return null

            val arr = json.getJSONArray("files")
            if (arr.length() <= 0 || arr.length() > MAX_MANIFEST_FILES) return null

            val items = ArrayList<ManifestFileItem>(arr.length())
            var totalBytes = 0L
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val size = obj.getLong("size")
                if (size < 0L) return null
                // Prevent Long overflow on crafted totalBytes
                if (Long.MAX_VALUE - totalBytes < size) return null
                totalBytes += size
                val sha = obj.optString("sha", "").trim().lowercase()
                if (sha.isNotEmpty() && !isValidSha256(sha)) return null

                items.add(
                    ManifestFileItem(
                        id = sanitizeIdentifier(obj.getString("id"), 64),
                        name = sanitizeFileName(obj.getString("name")),
                        sizeBytes = size,
                        mimeType = sanitizeMimeType(obj.optString("mime", "application/octet-stream")),
                        sha256 = sha,
                        relativeCategory = sanitizeDisplayText(obj.optString("cat", "Files"), 24),
                    )
                )
            }
            val avatar = json.optString("av", "pilot").let { if (it in ALLOWED_AVATARS) it else "pilot" }
            TransferManifest(
                protocolVersion = version,
                sessionId = sid,
                senderDeviceId = sanitizeIdentifier(json.getString("did"), 32),
                senderName = sanitizeDisplayText(json.optString("dn", "SUii Peer"), 32),
                senderAvatarId = avatar,
                files = items,
                streamHash = json.optBoolean("sh", false),
            )
        }.getOrNull()
    }

    fun sanitizeFileName(raw: String): String {
        val leaf = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = leaf
            .replace(Regex("[\\u0000-\\u001F\\u007F<>:\"|?*\\\\/]"), "_")
            .replace("..", "_")
            .trim()
        if (cleaned.isBlank() || cleaned.startsWith('.') || cleaned.all { it == '_' || it == '.' }) {
            return "suii_file_${System.currentTimeMillis()}"
        }
        return cleaned.take(150)
    }

    fun sanitizeIdentifier(raw: String, maxLen: Int): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_-]"), "").take(maxLen)
        return cleaned.ifBlank { "id_${System.currentTimeMillis() % 100000}" }
    }

    fun sanitizeDisplayText(raw: String, maxLen: Int): String {
        val cleaned = raw.replace(Regex("[\\u0000-\\u001F\\u007F\\r\\n\\t]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(maxLen)
        return cleaned.ifBlank { "SUii Peer" }
    }

    fun sanitizeMimeType(raw: String): String {
        val cleaned = raw.trim().lowercase()
        return if (Regex("^[a-z0-9.+-]+/[a-z0-9.+-]+$").matches(cleaned)) cleaned else "application/octet-stream"
    }

    fun writeRawFrame(out: DataOutputStream, type: Byte, payload: ByteArray) {
        writeRawFrameSlice(out, type, payload, 0, payload.size)
    }

    fun writeRawFrameSlice(out: DataOutputStream, type: Byte, payload: ByteArray, offset: Int, length: Int) {
        if (length < 0 || length > ProtocolConstants.MAX_DATA_FRAME_BYTES || offset < 0 || offset + length > payload.size) {
            throw IOException("Frame exceeds max allowed size: $length")
        }
        out.writeByte(type.toInt())
        out.writeInt(length)
        out.write(payload, offset, length)
        out.flush()
    }

    fun readRawFrame(input: DataInputStream): Pair<Byte, ByteArray> {
        val type = input.readByte()
        val length = input.readInt()
        if (length < 0 || length > ProtocolConstants.MAX_DATA_FRAME_BYTES) {
            throw IOException("Invalid frame length: $length")
        }
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return type to bytes
    }

    /**
     * Reads a frame directly into [reusableBuf] when it fits, avoiding a heap allocation per chunk.
     * Returns Pair(frameType, payloadLength).
     */
    fun readRawFrameInto(input: DataInputStream, reusableBuf: ByteArray): Pair<Byte, Int> {
        val type = input.readByte()
        val length = input.readInt()
        if (length < 0 || length > ProtocolConstants.MAX_DATA_FRAME_BYTES || length > reusableBuf.size) {
            throw IOException("Invalid frame length: $length")
        }
        input.readFully(reusableBuf, 0, length)
        return type to length
    }
}
