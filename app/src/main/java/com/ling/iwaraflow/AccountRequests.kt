package com.ling.iwaraflow

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Only display locally translated errors. The server may echo form data. */
internal class AccountFailure(val reason: Int, val status: Int = 0) : IOException()

internal fun Throwable.accountMessage(context: android.content.Context): String = when {
    this is AccountFailure && status == 451 -> IwaraApi.restrictedMessage()
    this is AccountFailure -> context.getString(reason)
    else -> context.getString(R.string.account_network_error)
}

/** Shared by login, registration and Wura. No automatic redirects, authentication replay or 503 retry. */
internal class AccountRequests(private val root: String, base: OkHttpClient) {
    private val client = base.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(25, TimeUnit.SECONDS).build()

    fun request(path: String, token: String? = null, body: JSONObject? = null, captcha: String? = null,
                donation: Boolean = false): JSONObject {
        val voucher = path == "user/vouchers"
        val request = Request.Builder().url("$root/$path")
            .header("Accept", "application/json").header("X-Site", "www.iwara.tv")
            .header("Origin", "https://www.iwara.tv").header("Referer", "https://www.iwara.tv/")
            .tag(RequestScheduler.Priority::class.java, RequestScheduler.Priority.INTERACTIVE)
        token?.let { request.header("Authorization", "Bearer $it") }
        captcha?.let { request.header("X-Captcha", it) }
        if (body != null || path == "user/token") request.post(object : RequestBody() {
            private val bytes = body?.toString()?.toByteArray() ?: ByteArray(0)
            override fun contentType() = "application/json; charset=utf-8".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        })
        val call = client.newRoutedCall(request.build())
        try {
            return call.execute().use { response ->
                val raw = response.body?.string().orEmpty()
                val data = runCatching { JSONObject(raw) }.getOrNull()
                if (!response.isSuccessful) {
                    val reason = when {
                        response.code == 451 -> R.string.access_restricted
                        response.code == 429 -> R.string.account_slow_down
                        path == "user/login" && response.code in 400..403 -> R.string.account_invalid_login
                        path == "user/token" && response.code in setOf(401, 403) -> R.string.account_expired
                        response.code == 401 -> R.string.ui_b8f65691f992
                        voucher && response.code in setOf(400, 404, 409, 422) -> R.string.wallet_invalid_code
                        voucher && response.code == 403 -> R.string.wallet_rejected
                        voucher -> R.string.wallet_unknown
                        donation && (response.code >= 500 || response.code == 408 || response.isRedirect) -> R.string.donation_unknown
                        data?.optString("message") == "errors.notEnoughBalance" -> R.string.donation_balance_low
                        data?.optString("message") == "errors.invalidAmount" -> R.string.donation_invalid
                        donation -> R.string.donation_refused
                        response.code == 403 && data == null && path in setOf("captcha", "user/register", "user/activate") -> R.string.signup_web_required
                        path == "user/activate" -> R.string.signup_activation_error
                        path == "user/register" -> R.string.signup_email_error
                        else -> R.string.account_network_error
                    }
                    throw AccountFailure(reason, response.code)
                }
                if (voucher) {
                    // A lost reply, challenge or processing acknowledgement must not trigger a replay.
                    if (response.code == 202 || (data == null && response.code != 204) ||
                        data?.opt("success") == false || data?.optString("message")?.startsWith("errors.") == true ||
                        (data?.optJSONArray("errors")?.length() ?: 0) > 0) throw AccountFailure(R.string.wallet_unknown)
                    return@use JSONObject()
                }
                // A challenge or an HTML error with HTTP 200 is never a successful form submission.
                if (data == null && !(donation && raw.isBlank())) {
                    throw AccountFailure(if (donation) R.string.donation_unknown else R.string.account_network_error)
                }
                data ?: JSONObject()
            }
        } catch (error: IOException) {
            if (voucher && error !is AccountFailure) throw AccountFailure(R.string.wallet_unknown)
            if (error is AccountFailure || !donation) throw error
            throw AccountFailure(R.string.donation_unknown)
        }
    }
}
