package com.ling.iwaraflow

import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal fun IwaraAuthor.canReceiveDonation(viewer: String): Boolean =
    creatorProgram && viewer.isNotBlank() && id != viewer && id != "null" &&
        id.matches(Regex("[A-Za-z0-9_-]+")) && username.isNotBlank() && username != "null"

internal class DonationOffer(val owner: VideoLikeStore.Snapshot, val recipient: IwaraAuthor, val balance: Long) {
    val consumed = AtomicBoolean()
}

/** Bind a one-time confirmation to the payer, verified recipient and amount in whole Wura. */
internal class DonationClient(root: String, base: OkHttpClient, private val accounts: VideoLikeStore,
                              private val token: () -> String?) {
    private val requests = AccountRequests(root, base)

    private fun verify(owner: VideoLikeStore.Snapshot, author: IwaraAuthor) {
        if (!accounts.isCurrent(owner) || !author.canReceiveDonation(owner.account))
            throw AccountFailure(R.string.donation_unavailable)
    }

    private fun balance(owner: VideoLikeStore.Snapshot, auth: String): Long {
        val me = requests.request("user", auth)
        if (me.optJSONObject("user")?.optString("id") != owner.account)
            throw AccountFailure(R.string.donation_unavailable)
        return me.opt("balance")?.toString()?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw AccountFailure(R.string.donation_unavailable)
    }

    fun prepare(author: IwaraAuthor): DonationOffer {
        val owner = accounts.snapshot()
        verify(owner, author)
        val auth = token() ?: throw AccountFailure(R.string.ui_b8f65691f992)
        val available = balance(owner, auth)
        verify(owner, author)
        return DonationOffer(owner, author, available)
    }

    fun send(offer: DonationOffer, amount: Long, message: String) {
        val author = offer.recipient
        verify(offer.owner, author)
        if (amount !in 1..offer.balance) throw AccountFailure(R.string.donation_invalid)
        if (!offer.consumed.compareAndSet(false, true)) throw AccountFailure(R.string.donation_unknown)
        val auth = token() ?: throw AccountFailure(R.string.ui_b8f65691f992)
        val profile = requests.request("profile/${UriEncoder.encodePath(author.username)}", auth).optJSONObject("user")
        if (profile == null || profile.optString("id") != author.id || profile.opt("creatorProgram") != true ||
            profile.optString("username") != author.username) throw AccountFailure(R.string.donation_unavailable)
        if (amount > balance(offer.owner, auth)) throw AccountFailure(R.string.donation_balance_low)
        val body = JSONObject().put("amount", amount)
            .put("message", message.trim().ifEmpty { null } ?: JSONObject.NULL)
            .put("source", JSONObject().put("type", "user").put("id", author.id))
        verify(offer.owner, author)
        requests.request("user/${author.id}/donate", auth, body, donation = true)
    }
}
