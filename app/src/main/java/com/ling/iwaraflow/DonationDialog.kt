package com.ling.iwaraflow

import android.app.Activity
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

/** Only populated by the profile response. Navigation extras and cached videos grant no rights. */
internal class DonationDialog(private val activity: Activity, private val api: IwaraApi,
                              private val prefs: AppPrefs, private val button: Button) {
    private var recipient: IwaraAuthor? = null
    private var dialog: AlertDialog? = null
    private var busy = false
    private var closed = false
    private fun alive() = !closed && !activity.isFinishing && !activity.isDestroyed

    fun bind(author: IwaraAuthor) {
        recipient = author
        refresh()
    }

    fun refresh() {
        val author = recipient
        if (author == null || !author.canReceiveDonation(prefs.accountId) || !api.isLoggedIn()) {
            button.visibility = View.GONE
            return
        }
        button.visibility = View.VISIBLE
        button.isEnabled = !busy
        button.setOnClickListener {
            if (busy || !alive()) return@setOnClickListener
            busy = true
            button.isEnabled = false
            api.prepareDonation(author) { result -> activity.runOnUiThread {
                if (!alive()) return@runOnUiThread
                result.onSuccess { compose(it) }.onFailure { finish(it) }
            } }
        }
    }

    private fun compose(offer: DonationOffer) {
        if (offer.balance == 0L) return finish(AccountFailure(R.string.donation_balance_low))
        val recipientLabel = "@${offer.recipient.username}"
        val pad = (22 * activity.resources.displayMetrics.density).toInt()
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, 0)
        }
        val amount = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = activity.getString(R.string.donation_amount)
            isSaveEnabled = false
        }
        val message = EditText(activity).apply {
            hint = activity.getString(R.string.donation_message)
            filters = arrayOf(InputFilter.LengthFilter(200))
            isSaveEnabled = false
        }
        panel.addView(amount)
        panel.addView(message)
        val sheet = AlertDialog.Builder(activity).setTitle(R.string.donate)
            .setMessage(activity.getString(R.string.donation_summary, recipientLabel, offer.balance.wuraNumber()))
            .setView(ScrollView(activity).apply { addView(panel) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.donation_review, null).create()
        dialog = sheet
        sheet.setOnDismissListener { if (dialog === sheet) finish() }
        sheet.show()
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = amount.text.toString().trim().toLongOrNull()
            if (value == null || value !in 1..offer.balance) {
                amount.error = activity.getString(R.string.donation_invalid)
                return@setOnClickListener
            }
            val note = message.text.toString().trim()
            val confirm = AlertDialog.Builder(activity).setTitle(R.string.donation_review)
                .setMessage(activity.getString(R.string.donation_confirm, value.wuraNumber(), recipientLabel, (offer.balance - value).wuraNumber()) +
                    if (note.isBlank()) "" else "\n\n$note")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.donation_send, null).create()
            dialog = confirm
            sheet.dismiss()
            confirm.setOnDismissListener { if (dialog === confirm) finish() }
            confirm.show()
            confirm.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                confirm.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                confirm.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                confirm.setCancelable(false)
                confirm.setMessage(activity.getString(R.string.donation_pending))
                api.sendDonation(offer, value, note) { result -> activity.runOnUiThread {
                    if (!alive()) return@runOnUiThread
                    dialog = null
                    confirm.dismiss()
                    if (result.isSuccess) Toast.makeText(activity,
                        activity.getString(R.string.donation_success, value.wuraNumber(), recipientLabel), Toast.LENGTH_LONG).show()
                    finish(result.exceptionOrNull())
                } }
            }
        }
    }

    private fun finish(error: Throwable? = null) {
        dialog = null
        busy = false
        if (!alive()) return
        if (error is AccountFailure && error.reason in setOf(R.string.donation_unavailable, R.string.donation_unknown)) {
            recipient = null
        }
        refresh()
        if (error != null) {
            val alert = AlertDialog.Builder(activity).setTitle(R.string.donate)
                .setMessage(error.accountMessage(activity))
            if (error is AccountFailure && error.reason == R.string.donation_balance_low) {
                alert.setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.wallet_topup) { _, _ ->
                        activity.startActivity(android.content.Intent(activity, WuraActivity::class.java))
                    }
            } else alert.setPositiveButton(android.R.string.ok, null)
            dialog = alert.show()
        }
    }

    fun close() {
        closed = true
        dialog?.dismiss()
        dialog = null
    }
}
