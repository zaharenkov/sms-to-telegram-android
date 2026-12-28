package ru.smsforward.telegram

import android.util.Base64
import org.json.JSONObject
import ru.smsforward.webproxy.ProxyInput
import java.security.SecureRandom
import java.util.UUID

internal class WebProxyDraft(
    val address: String = "",
    val apiId: String = "",
    val apiHash: String = ""
) {
    fun json() = JSONObject().put("address", address).put("apiId", apiId).put("apiHash", apiHash)

    companion object {
        fun fromJson(json: JSONObject, previous: WebProxy? = null): WebProxyDraft {
            val address = json.getString("address")
            val hash = json.getString("apiHash")
            val apiId = json.getString("apiId")
            if (!json.has("secret")) return WebProxyDraft(address, apiId, hash)

            val secret = json.getString("secret")
            val link = try {
                val input = if (address.startsWith("tg://") || address.startsWith("https://t.me/")) {
                    ProxyInput.parseLink(address)
                } else {
                    ProxyInput.parse(
                        address.ifBlank { previous?.address().orEmpty() }, secret.ifBlank { previous?.secret.orEmpty() }
                    )
                }
                WebProxy.shareLink(input)
            } catch (_: IllegalArgumentException) {
                address
            }
            return WebProxyDraft(link, apiId, hash.ifBlank { previous?.apiHash.orEmpty() })
        }
    }
}

internal data class WebProxy(
    val host: String,
    val path: String,
    val secret: String,
    val apiId: Int,
    val apiHash: String,
    val directory: String,
    val databaseKey: String
) {
    fun input(): ProxyInput = ProxyInput.parse(address(), secret)

    fun address(): String = if (path.isEmpty()) host else "$host/$path"

    fun shareLink(): String = shareLink(input())

    fun json(): JSONObject = JSONObject().put("host", host).put("path", path).put("secret", secret)
        .put("apiId", apiId).put("apiHash", apiHash).put("directory", directory).put("databaseKey", databaseKey)

    override fun toString() = "WebProxy"

    companion object {
        fun shareLink(input: ProxyInput): String {
            val linkSecret = if (input.path.isEmpty()) input.secret else {
                val marked = byteArrayOf(0x70) + input.secret.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                Base64.encodeToString(marked, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            }
            val address = if (input.path.isEmpty()) input.host else "${input.host}/${input.path}"
            return android.net.Uri.Builder().scheme("https").authority("t.me").appendPath("webproxy")
                .appendQueryParameter("server", address).appendQueryParameter("secret", linkSecret).build().toString()
        }

        fun create(input: ProxyInput, apiId: Int, apiHash: String, previous: WebProxy?): WebProxy {
            require(apiId > 0 && apiHash.matches(Regex("[a-fA-F0-9]{32}")))
            if (previous != null && previous.host == input.host && previous.path == input.path &&
                previous.secret == input.secret && previous.apiId == apiId && previous.apiHash == apiHash
            ) return previous
            val key = ByteArray(32).also(SecureRandom()::nextBytes)
            return WebProxy(input.host, input.path, input.secret, apiId, apiHash, UUID.randomUUID().toString(),
                Base64.encodeToString(key, Base64.NO_WRAP))
        }

        fun fromJson(json: JSONObject) = WebProxy(
            json.getString("host"), json.getString("path"), json.getString("secret"), json.getInt("apiId"),
            json.getString("apiHash"), json.getString("directory"), json.getString("databaseKey")
        )
    }
}
