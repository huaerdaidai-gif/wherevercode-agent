package wherevercode.agent.core.transport

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * Hand 零摩擦配对负载（二维码 / 配对链接 / JSON）。
 *
 * 契约（与 server/hand_server.py build_hand_pairing_link、iOS HandPairingPayload 同版）：
 * - URL：`wherevercode://pair-hand?h=<host>&p=<port>&fp=<sha256_hex>&c=<6_digits>&n=<name>&d=<device_id>&ph=<public_host>`
 * - JSON：`{"type":"wherevercode_hand_pair","host":...,"port":18743,"fingerprint":...,"code":...,"name":...,"device_id":...,"public_host":...}`
 *
 * 链接中不含任何长期密钥或令牌：仅包含目标地址、服务端公钥指纹（用于防中间人校验）与一次性 6 位配对码。
 */
data class HandPairingPayload(
    val host: String,
    val port: Int,
    val fingerprintSha256: String,
    val code: String,
    val displayName: String = "",
    val deviceId: String = "",
    val publicHost: String = "",
) {
    companion object {
        const val SCHEME = "wherevercode"
        const val HOST = "pair-hand"
        const val JSON_TYPE = "wherevercode_hand_pair"

        fun parse(raw: String): HandPairingPayload? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("{")) {
                return parseJson(trimmed)
            }
            return parseUri(trimmed)
        }

        private fun parseJson(trimmed: String): HandPairingPayload? {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            val type = obj.optString("type", "").trim()
            if (type.isNotEmpty() && type != JSON_TYPE) return null
            val host = obj.optString("host", "").trim()
            val port = obj.optInt("port", DirectTransport.HAND_PORT)
            val fp = obj.optString("fingerprint", obj.optString("fp", "")).trim()
            val code = obj.optString("code", obj.optString("c", "")).trim()
            val name = obj.optString("name", obj.optString("display_name", "")).trim()
            val deviceId = obj.optString("device_id", obj.optString("d", "")).trim()
            val publicHost = obj.optString("public_host", obj.optString("ph", "")).trim()
            return validated(host, port, fp, code, name, deviceId, publicHost)
        }

        private fun parseUri(trimmed: String): HandPairingPayload? {
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            if (!SCHEME.equals(uri.scheme, ignoreCase = true)) return null
            if (!HOST.equals(uri.host, ignoreCase = true)) return null
            val rawQuery = uri.rawQuery ?: return null
            val params = linkedMapOf<String, String>()
            for (part in rawQuery.split("&")) {
                if (part.isEmpty()) continue
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val key = decodeQueryComponent(part.substring(0, idx))
                val value = decodeQueryComponent(part.substring(idx + 1))
                params[key] = value
            }
            val host = params["h"]?.trim().orEmpty()
            val port = params["p"]?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                ?: if (params.containsKey("p")) return null else DirectTransport.HAND_PORT
            val fp = params["fp"]?.trim().orEmpty()
            val code = params["c"]?.trim().orEmpty()
            val name = params["n"]?.trim().orEmpty()
            val deviceId = params["d"]?.trim().orEmpty()
            val publicHost = params["ph"]?.trim().orEmpty()
            return validated(host, port, fp, code, name, deviceId, publicHost)
        }

        private fun decodeQueryComponent(value: String): String =
            runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

        private fun validated(
            host: String,
            port: Int,
            fingerprint: String,
            code: String,
            displayName: String,
            deviceId: String,
            publicHost: String,
        ): HandPairingPayload? {
            if (host.isEmpty() || host.any { it.isWhitespace() }) return null
            if (port !in 1..65535) return null
            if (!Discovery.isValidFingerprintSha256(fingerprint)) return null
            if (!PairingClient.isValidPairCode(code)) return null
            if (displayName.lowercase() == "agy") return null
            val cleanPub = publicHost.trim().takeIf { it.isNotEmpty() && it != host && it.none { ch -> ch.isWhitespace() } }.orEmpty()
            return HandPairingPayload(
                host = host,
                port = port,
                fingerprintSha256 = fingerprint.lowercase(),
                code = code,
                displayName = displayName,
                deviceId = deviceId,
                publicHost = cleanPub,
            )
        }
    }
}
