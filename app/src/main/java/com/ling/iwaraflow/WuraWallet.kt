package com.ling.iwaraflow

import androidx.core.net.toUri
import android.content.Intent
import android.os.Bundle
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale

/** Balance belongs to the authenticated account response, never a public author or a cached work. */
internal class MyProfile(val author: IwaraAuthor, val balance: Long?, val revision: Long) {
    fun isCurrent(id: String?) = author.id.isNotBlank() && author.id != "null" &&
        author.id == id && revision == SecureSessionStore.accountRevision
}

internal fun JSONObject.wuraBalance(): Long? = opt("balance")?.toString()?.toLongOrNull()?.takeIf { it >= 0 }

internal fun Long.wuraNumber(): String = NumberFormat.getIntegerInstance(Locale.US).format(this)

/** Match the dashboard's four variations. Visiting the product does not add anything to a cart. */
internal enum class WuraPack(val amount: Long, val usd: String, private val size: String) {
    SMALL(10_000, "11.00", "Small"),
    MEDIUM(25_000, "27.50", "Medium"),
    LARGE(50_000, "55.00", "Large"),
    BUNDLE(100_000, "110.00", "Bundle");

    fun shopIntent(): Intent {
        val product = "https://iwara.shop/product/custom-bundle/".toUri().buildUpon()
            .appendQueryParameter("attribute_size", size).build()
        // Android Custom Tabs protocol. Unsupported browsers open the same HTTPS product page.
        return Intent(Intent.ACTION_VIEW, product).addCategory(Intent.CATEGORY_BROWSABLE).apply {
            putExtras(Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) })
            putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
            putExtra("android.support.customtabs.extra.TOOLBAR_COLOR", 0xFF194B70.toInt())
        }
    }
}

internal class VoucherRedemption(private val requests: AccountRequests) {
    fun redeem(owner: String, auth: String, value: String, checkSession: () -> Unit) {
        val code = value.trim()
        if (!valid(code)) throw AccountFailure(R.string.wallet_invalid_code)
        checkSession()
        val me = requests.request("user", token = auth)
        if (owner.isBlank() || owner == "null" || me.optJSONObject("user")?.optString("id") != owner)
            throw AccountFailure(R.string.wallet_owner_changed)
        checkSession()
        requests.request("user/vouchers", token = auth, body = JSONObject().put("code", code))
    }

    companion object {
        fun valid(code: String) = code.length in 1..256 && code.none { it.isWhitespace() || it.isISOControl() }
    }
}
