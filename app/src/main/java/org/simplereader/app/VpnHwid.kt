package org.simplereader.app

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

// Scope the identifier to the subscription origin so different providers cannot
// correlate the raw Android identifier. Do not include the subscription token.
internal fun subscriptionHwid(seed: String, origin: URI): String {
    require(seed.isNotBlank())
    val host = requireNotNull(origin.host).lowercase(Locale.ROOT)
    val port = if (origin.port == -1) 443 else origin.port
    return MessageDigest.getInstance("SHA-256")
        .digest("Librum-HWID-v1|$host|$port|$seed".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
}

internal fun hwidResponseProblem(header: (String) -> String?): String? {
    fun enabled(name: String): Boolean = header(name)?.trim()?.let {
        it.equals("true", true) || it == "1"
    } == true
    return when {
        enabled("x-hwid-max-devices-reached") || enabled("x-hwid-limit") ->
            "Лимит VPN-устройств исчерпан. Удалите неиспользуемое устройство в боте провайдера и повторите."
        enabled("x-hwid-not-supported") ->
            "Провайдер не принял HWID Librum. Запросите поддержку стороннего клиента или рабочий профиль VLESS."
        else -> null
    }
}

// HttpURLConnection headers must not contain control characters or non-ASCII text.
internal fun deviceHeader(value: String): String = value
    .map { if (it in ' '..'~') it else ' ' }.joinToString("").trim().take(128)
