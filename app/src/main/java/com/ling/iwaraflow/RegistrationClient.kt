package com.ling.iwaraflow

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject

/** The activation URL is user input, never a network destination. */
internal class ActivationLink private constructor(val expires: String, val hash: String, val userId: String) {
    companion object {
        fun parse(value: String): ActivationLink? {
            val raw = value.trim()
            if (raw.length > 4096 || '\\' in raw || raw.any { it.isWhitespace() }) return null
            val url = raw.toHttpUrlOrNull() ?: return null
            if (!url.isHttps || url.host !in setOf("www.iwara.tv", "iwara.tv") || url.port != 443 ||
                url.username.isNotEmpty() || url.password.isNotEmpty() || url.encodedPath != "/activate" ||
                url.fragment != null) return null
            fun field(key: String) = url.queryParameterValues(key).singleOrNull()
                ?.takeIf { it.length in 1..512 && it.all { c -> c.code in 33..126 } }
            val expires = field("expires")?.takeIf { it.toLongOrNull() != null } ?: return null
            val hash = field("hash") ?: return null
            val id = field("userId")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) } ?: return null
            return ActivationLink(expires, hash, id)
        }
    }
}

internal class RegistrationClient(root: String = IwaraApi.DEFAULT_API_ROOT) : java.io.Closeable {
    private val base = OkHttpClient.Builder().addInterceptor(RequestScheduler).build()
    private val requests = AccountRequests(root, base)
    class Captcha(val id: String, val bitmap: Bitmap)

    fun captcha(): Captcha {
        val data = requests.request("captcha")
        fun invalid(): Nothing = throw AccountFailure(R.string.signup_web_required)
        val id = (data.opt("id") as? String)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,256}")) } ?: invalid()
        val encoded = data.optString("data").substringAfter("base64,")
        if (encoded.length !in 1..1_000_000) invalid()
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull() ?: invalid()
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        if (size.outWidth !in 1..2048 || size.outHeight !in 1..1024) invalid()
        return Captcha(id, BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: invalid())
    }

    fun register(email: String, captcha: Captcha, answer: String) {
        if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches() || !answer.matches(Regex("[a-zA-Z0-9]{1,32}")))
            throw AccountFailure(R.string.signup_email_error)
        val locale = AppLanguage.current.substringBefore('-').takeIf { it in setOf("zh", "ja", "en") } ?: "en"
        requests.request("user/register", body = JSONObject().put("email", email).put("locale", locale),
            captcha = "${captcha.id}:$answer")
    }

    fun activate(link: ActivationLink, name: String, username: String, password: String) {
        if (name.isBlank() || !username.matches(Regex("[a-z0-9_-]+")) || password.length < 6)
            throw AccountFailure(R.string.signup_invalid_profile)
        val body = JSONObject().put("expires", link.expires).put("hash", link.hash).put("userId", link.userId)
            .put("name", name).put("username", username).put("password", password)
        val response = requests.request("user/activate", body = body)
        // Do not replace a live app session or persist the returned token. Use normal login afterwards.
        if ((response.opt("token") as? String).isNullOrBlank()) throw AccountFailure(R.string.signup_activation_error)
    }

    override fun close() = HttpClientCleanup.close(base)
}
