package com.ling.iwaraflow

import android.content.ActivityNotFoundException
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged

/** Shopping is hosted by Iwara Shop. Only deliberate voucher redemption uses the app account. */
class WuraActivity : AdaptiveActivity() {
    private lateinit var api: IwaraApi
    private lateinit var amount: TextView
    private lateinit var refresh: Button
    private lateinit var shop: Button
    private lateinit var redeem: Button
    private lateinit var code: EditText
    private lateinit var notice: TextView
    private lateinit var result: TextView
    private lateinit var recipient: TextView
    private var profile: MyProfile? = null
    private var selected = WuraPack.SMALL
    private var loading = false
    private var submitting = false
    private var returningFromShop = false
    private var confirmation: AlertDialog? = null
    private val tiles = mutableMapOf<WuraPack, LinearLayout>()
    private val sessionRevision = SecureSessionStore.accountRevision
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wura)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        api = IwaraApi(this)
        findViewById<View>(R.id.walletBack).setOnClickListener { finish() }
        amount = findViewById(R.id.walletAmount)
        refresh = findViewById(R.id.walletAction)
        refresh.setText(R.string.wallet_refresh)
        refresh.setOnClickListener { load() }
        notice = findViewById(R.id.walletNotice)
        recipient = findViewById(R.id.walletRecipient)
        code = findViewById(R.id.walletCode)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            code.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        redeem = findViewById(R.id.walletRedeem)
        result = findViewById(R.id.walletResult)
        shop = findViewById(R.id.walletShop)
        shop.setOnClickListener { openShop() }
        redeem.setOnClickListener { confirm() }
        code.doAfterTextChanged {
            if (!it.isNullOrEmpty()) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            updateControls()
        }
        returningFromShop = savedInstanceState?.getBoolean("shop") == true
        selected = WuraPack.entries.firstOrNull { it.name == savedInstanceState?.getString("pack") } ?: WuraPack.SMALL
        buildPacks()
        if (savedInstanceState?.getBoolean("pending") == true) result.showText(getString(R.string.wallet_unknown))
        load()
    }

    private fun buildPacks() {
        val panel = findViewById<LinearLayout>(R.id.walletPacks)
        WuraPack.entries.chunked(2).forEach { packs ->
            val row = LinearLayout(this)
            panel.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            packs.forEachIndexed { index, pack ->
                val value = "${pack.amount.wuraNumber()} Wura"
                val price = "US$" + pack.usd
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    gravity = Gravity.CENTER
                    isFocusable = true
                    contentDescription = "$value, $price"
                    setOnClickListener { selected = pack; paintPacks() }
                }
                val quantity = TextView(this).apply {
                    text = value; textSize = 15f; gravity = Gravity.CENTER
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    setAutoSizeTextTypeUniformWithConfiguration(11, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                box.addView(quantity, LinearLayout.LayoutParams(-1, dp(24)))
                box.addView(TextView(this).apply {
                    text = price; textSize = 13f; gravity = Gravity.CENTER; setTextColor(getColor(R.color.page_accent))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
                tiles[pack] = box
                row.addView(box, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(index * 10) })
            }
        }
        paintPacks()
    }

    private fun paintPacks() {
        tiles.forEach { (pack, box) ->
            val checked = pack == selected
            val accent = getColor(R.color.page_accent)
            box.isSelected = checked
            val shape = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(getColor(if (checked) R.color.page_header else R.color.page_surface))
                setStroke(dp(if (checked) 2 else 1), if (checked) accent else getColor(R.color.page_border))
            }
            box.background = RippleDrawable(android.content.res.ColorStateList.valueOf(0x26285C7B), shape, null)
            (box.getChildAt(0) as TextView).setTextColor(if (checked) accent else getColor(R.color.page_text))
        }
    }

    private fun TextView.showText(value: String) {
        text = value
        visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateControls() {
        val ready = profile != null && !loading && !submitting
        refresh.isEnabled = !loading && !submitting
        refresh.alpha = if (refresh.isEnabled) 1f else .6f
        shop.isEnabled = ready
        shop.alpha = if (ready) 1f else .55f
        code.isEnabled = !submitting
        redeem.isEnabled = ready && code.text.isNotBlank()
        redeem.alpha = if (redeem.isEnabled) 1f else .5f
        redeem.setText(if (submitting) R.string.wallet_submitting else R.string.wallet_redeem)
    }

    private fun stillHere() = !isFinishing && !isDestroyed
    private fun verifySession(): Boolean {
        if (sessionRevision == SecureSessionStore.accountRevision &&
            profile?.isCurrent(api.currentLoginId()) != false) return true
        code.text.clear()
        Toast.makeText(this, R.string.wallet_owner_changed, Toast.LENGTH_LONG).show()
        finish()
        return false
    }

    private fun load() {
        if (loading || submitting || !verifySession()) return
        loading = true
        updateControls()
        notice.showText(getString(R.string.wallet_loading))
        api.myProfile { reply -> runOnUiThread {
            if (!stillHere() || !verifySession()) return@runOnUiThread
            loading = false
            reply.onSuccess { bindProfile(it) }.onFailure {
                profile = null
                amount.setText(R.string.wallet_dash)
                recipient.text = ""
                notice.showText(if (api.isLoggedIn()) it.accountMessage(this) else getString(R.string.ui_b8f65691f992))
                updateControls()
            }
        } }
    }

    internal fun bindProfile(owner: MyProfile) {
        profile = owner
        amount.text = owner.balance?.wuraNumber() ?: getString(R.string.wallet_dash)
        recipient.text = getString(R.string.wallet_recipient, owner.label)
        notice.showText(if (owner.balance == null) getString(R.string.wallet_balance_unavailable) else "")
        updateControls()
    }

    private val MyProfile.label get() = author.username.takeIf { it.isNotBlank() }?.let { "@$it" } ?: author.name.ifBlank { author.id }

    private fun openShop() {
        if (profile == null || loading || submitting || !verifySession()) return
        try {
            returningFromShop = true
            startActivity(selected.shopIntent())
        } catch (_: ActivityNotFoundException) {
            returningFromShop = false
            notice.showText(getString(R.string.wallet_no_browser))
        }
    }

    override fun onResume() {
        super.onResume()
        if (!verifySession()) return
        if (returningFromShop) {
            returningFromShop = false
            load()
            findViewById<ScrollView>(R.id.walletScroll).apply { post { fullScroll(View.FOCUS_DOWN) } }
        }
    }

    private fun confirm() {
        val owner = profile ?: return
        if (submitting || loading || confirmation != null || !verifySession()) return
        val value = code.text.toString().trim()
        if (!VoucherRedemption.valid(value)) {
            code.error = getString(R.string.wallet_invalid_code)
            return
        }
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(code.windowToken, 0)
        val prompt = AlertDialog.Builder(this)
            .setTitle(R.string.wallet_confirm)
            .setMessage(getString(R.string.wallet_confirm_for, owner.label))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.wallet_redeem) { _, _ ->
                if (stillHere() && !submitting && verifySession()) submit(owner, value)
            }.create()
        confirmation = prompt
        prompt.setOnDismissListener { confirmation = null }
        prompt.show()
    }

    private fun submit(owner: MyProfile, value: String) {
        submitting = true
        result.showText("")
        updateControls()
        api.redeemVoucher(owner, value) { reply -> runOnUiThread {
            if (!stillHere() || !verifySession()) return@runOnUiThread
            submitting = false
            val error = reply.exceptionOrNull()
            val unknown = error is AccountFailure && error.reason == R.string.wallet_unknown
            result.showText(error?.accountMessage(this) ?: getString(R.string.wallet_success))
            if (error == null || unknown) {
                code.text.clear()
                load()
            }
            updateControls()
            result.post { result.requestRectangleOnScreen(android.graphics.Rect(0, 0, result.width, result.height)) }
        } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pack", selected.name)
        outState.putBoolean("shop", returningFromShop)
        outState.putBoolean("pending", submitting)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        confirmation?.dismiss()
        api.close()
        super.onDestroy()
    }
}
