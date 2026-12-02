package org.simplereader.app

import android.content.Context
import android.net.Network
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val MAX_SUBSCRIPTION = 256 * 1024
private const val MAX_INPUT = 8192
private val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)

internal class VpnProblem(message: String) : IOException(message)

internal fun subscriptionInput(raw: String): URI? {
    val value = raw.trim()
    if (value.length !in 1..MAX_INPUT || value.any { it.isISOControl() || it.isWhitespace() }) return null
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (uri.scheme.equals("vless", true)) return uri.takeIf(::workingVless)
    return uri.takeIf {
        it.scheme.equals("https", true) && !it.host.isNullOrBlank() &&
            it.rawUserInfo == null && it.rawFragment == null && (it.port == -1 || it.port in 1..65535)
    }
}

private fun workingVless(uri: URI): Boolean {
    if (!uri.scheme.equals("vless", true) || uri.host.isNullOrBlank() || uri.port !in 2..65535) return false
    val user = uri.rawUserInfo ?: return false
    if (!uuid.matches(user) || user.lowercase().filterNot { it == '-' }.toSet().size == 1) return false
    // Keep diagnostics and packaged profiles free of provider labels.
    return uri.host != "0.0.0.0" && uri.host != "[::]"
}

internal fun subscriptionNodes(body: String, requiresSupportedClient: Boolean = false): List<String> {
    val text = body.trim().removePrefix("\uFEFF").trim()
    val content = if (text.contains("://")) text else {
        val compact = text.filterNot(Char::isWhitespace)
        val decoded = runCatching { Base64.getDecoder().decode(compact) }
            .recoverCatching { Base64.getUrlDecoder().decode(compact) }.getOrDefault(byteArrayOf())
        decoded.toString(Charsets.UTF_8)
    }
    val lines = content.lineSequence().map(String::trim).filter { it.startsWith("vless://", true) }
    val result = lines.mapNotNull { line ->
        subscriptionInput(line)?.toASCIIString()?.substringBefore('#')
    }.distinct().toList()
    if (result.sumOf(String::length) > MAX_SUBSCRIPTION) {
        throw VpnProblem("Список VPN-профилей слишком большой.")
    }
    if (result.isNotEmpty()) return result
    if (requiresSupportedClient) throw VpnProblem("Провайдер требует поддерживаемый клиент и привязку устройства. Запросите у него профиль VLESS для другого клиента.")
    throw VpnProblem("Подписка не содержит рабочего профиля VLESS.")
}

// Android 10+ ANDROID_ID is scoped to the app signing key, user and device.
// A locally persisted random seed is used only if Android does not supply an ID.
private fun deviceSeed(context: Context): String {
    val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
    if (!androidId.isNullOrBlank() && androidId != "9774d56d682e549c" && androidId.any { it != '0' }) {
        return androidId
    }
    val file = AtomicFile(File(context.noBackupFilesDir, "librum-hwid-seed"))
    val saved = runCatching { file.readFully().toString(Charsets.UTF_8) }.getOrNull()
    if (saved != null && uuid.matches(saved)) return saved
    val seed = java.util.UUID.randomUUID().toString()
    val stream = file.startWrite()
    try {
        stream.write(seed.toByteArray(Charsets.UTF_8))
        file.finishWrite(stream)
    } catch (e: Exception) {
        file.failWrite(stream)
        throw e
    }
    return seed
}

internal class SubscriptionFetch(context: Context, private val underlying: Network) {
    private val appContext = context.applicationContext
    @Volatile private var connection: HttpURLConnection? = null
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        connection?.disconnect()
    }

    fun load(input: URI): List<String> {
        if (input.scheme.equals("vless", true)) return subscriptionNodes(input.toASCIIString())
        // Direct VLESS profiles bypass HTTP entirely and do not disclose a HWID.
        val hwid = subscriptionHwid(deviceSeed(appContext), input)
        var url = input
        repeat(5) {
            active()
            if (cancelled) throw java.util.concurrent.CancellationException()
            val request = underlying.openConnection(url.toURL()) as HttpURLConnection
            connection = request
            try {
                request.instanceFollowRedirects = false
                request.connectTimeout = 12_000
                request.readTimeout = 12_000
                request.setRequestProperty("User-Agent", "Librum/${BuildConfig.VERSION_NAME} (Android)")
                request.setRequestProperty("x-hwid", hwid)
                request.setRequestProperty("x-device-os", "Android")
                deviceHeader(Build.VERSION.RELEASE).takeIf { it.isNotEmpty() }?.let {
                    request.setRequestProperty("x-ver-os", it)
                }
                deviceHeader(Build.MODEL).takeIf { it.isNotEmpty() }?.let {
                    request.setRequestProperty("x-device-model", it)
                }
                request.setRequestProperty("Accept", "text/plain, application/json")
                val status = request.responseCode
                if (status in setOf(301, 302, 303, 307, 308)) {
                    val location = request.getHeaderField("Location") ?: throw VpnProblem("Провайдер вернул неполное перенаправление.")
                    val next = runCatching { subscriptionInput(url.resolve(location).toString()) }.getOrNull()
                    if (next == null || !next.scheme.equals("https", true) ||
                        !next.host.equals(input.host, true) || (next.port.takeUnless { it == -1 } ?: 443) != (input.port.takeUnless { it == -1 } ?: 443))
                        throw VpnProblem("Подписка перенаправляет на другой сервер.")
                    url = next
                    return@repeat
                }
                hwidResponseProblem { request.getHeaderField(it) }?.let { throw VpnProblem(it) }
                if (status !in 200..299) throw VpnProblem("Не удалось получить подписку. Ответ сервера HTTP $status.")
                val body = request.inputStream.use { stream ->
                    val output = ByteArrayOutputStream(8192)
                    val chunk = ByteArray(8192)
                    while (true) {
                        active()
                        if (cancelled) throw java.util.concurrent.CancellationException()
                        val size = stream.read(chunk)
                        if (size < 0) break
                        if (output.size() + size > MAX_SUBSCRIPTION) throw VpnProblem("Ответ подписки слишком большой.")
                        output.write(chunk, 0, size)
                    }
                    output.toString(Charsets.UTF_8.name())
                }
                return subscriptionNodes(body)
            } finally {
                request.disconnect()
                connection = null
            }
        }
        throw VpnProblem("Слишком много перенаправлений в подписке.")
    }
}

internal class VpnProfileStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "librum-vpn-profile"))
    private val cipherName = "AES/GCM/NoPadding"
    private val alias = "LibrumVpnProfile"

    private fun key(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun read(): String? = runCatching {
        if (file.baseFile.length() !in 30L..(MAX_INPUT * 4L + 64)) return null
        val encrypted = file.readFully()
        val key = key(false) ?: return null
        val cipher = Cipher.getInstance(cipherName).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
        }
        cipher.doFinal(encrypted, 12, encrypted.size - 12).toString(Charsets.UTF_8)
    }.getOrNull()

    fun erase() { file.delete() }

    fun save(value: String) {
        val secret = key(true) ?: throw VpnProblem("Не удалось защитить подписку.")
        val cipher = Cipher.getInstance(cipherName).apply { init(Cipher.ENCRYPT_MODE, secret) }
        val payload = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val stream = file.startWrite()
        try {
            stream.write(payload)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }
}

