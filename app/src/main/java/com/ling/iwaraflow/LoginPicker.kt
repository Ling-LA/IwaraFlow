package com.ling.iwaraflow

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*

/** Only verified account metadata is bound to views. Credentials never enter view state. */
internal class LoginPicker(
    private val activity: Activity,
    private val api: IwaraApi,
    private val register: () -> Unit,
    private val signedIn: (IwaraAuthor) -> Unit,
    private val signOut: () -> Unit
) {
    private val saved = api.savedAccounts
    private val current = api.currentLoginId()
    private var choices = saved.list()
    private var selected = current ?: choices.firstOrNull()?.id
    private var managing = false
    private var busy = false
    private val blue = Color.rgb(0, 125, 218)
    private val ink = Color.rgb(25, 46, 67)
    private val muted = Color.rgb(81, 105, 127)
    private fun dp(value: Int) = (activity.resources.displayMetrics.density * value).toInt()
    private fun params(w: Int = -1, h: Int = -2, margin: Int = 0) =
        LinearLayout.LayoutParams(w, h).apply { topMargin = dp(margin) }
    private fun surface(fill: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(radius).toFloat()
    }
    private fun text(label: String, size: Int = 14, color: Int = ink) = TextView(activity).apply {
        text = label; textSize = size.toFloat(); setTextColor(color); gravity = Gravity.CENTER
    }
    private fun link(label: Int, action: () -> Unit) = text(activity.getString(label), 14, blue).apply {
        minHeight = dp(48); isFocusable = true
        setOnClickListener { if (!busy) action() }
    }
    private val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(16), dp(4), dp(16), dp(12))
    }
    private val dialog = AlertDialog.Builder(activity).setView(ScrollView(activity).apply { addView(body) }).create()
    private val status = text("", 13, muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val row = LinearLayout(activity).apply { gravity = Gravity.CENTER }
    private val credentials = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun field(label: Int, type: Int) = EditText(activity).apply {
        hint = activity.getString(label)
        inputType = InputType.TYPE_CLASS_TEXT or type
        setSingleLine(true)
        isSaveEnabled = false
        setTextColor(ink); setHintTextColor(muted); textSize = 16f
        background = surface(Color.rgb(239, 245, 251), 12)
        setPadding(dp(14), 0, dp(14), 0)
        credentials.addView(this, params(-1, dp(50), 8))
    }
    private val mail = field(R.string.ui_d6c176d5c424, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
    private val password = field(R.string.ui_a621ab606db2, InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
        transformationMethod = PasswordTransformationMethod.getInstance()
    }
    private fun option(label: Int) = CheckBox(activity).apply {
        setText(label); setTextColor(muted); textSize = 14f; minHeight = dp(48)
        buttonTintList = android.content.res.ColorStateList.valueOf(blue)
    }
    private val remember = option(R.string.login_save)
    private val automatic = option(R.string.login_auto)
    private val options = LinearLayout(activity).apply {
        gravity = Gravity.CENTER; addView(remember); addView(automatic)
    }
    private val submit = Button(activity).apply {
        setText(R.string.ui_1e2df9c3075a); isAllCaps = false; textSize = 17f
        background = surface(blue, 14); backgroundTintList = null; setTextColor(Color.WHITE)
        setOnClickListener { login() }
    }
    private val title = text("", 23).apply { setTypeface(null, Typeface.BOLD) }
    private val manage = link(R.string.login_manage) { managing = !managing; render() }
    private val add = link(R.string.login_another) { choose(null) }

    fun show() {
        val header = LinearLayout(activity).apply {
            addView(link(R.string.ui_c4fb62202bad) { dialog.dismiss(); register() })
            addView(Space(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(text("×", 24, muted).apply {
                contentDescription = activity.getString(android.R.string.cancel)
                setOnClickListener { if (!busy) dialog.dismiss() }
            }, dp(48), dp(48))
        }
        body.addView(header, params())
        body.addView(title, params())
        body.addView(HorizontalScrollView(activity).apply {
            isFillViewport = true
            addView(row, FrameLayout.LayoutParams(-2, -2))
        }, params(-1, -2, 12))
        body.addView(credentials, params())
        body.addView(options, params())
        body.addView(status, params())
        body.addView(submit, params(-1, dp(50), 10))
        body.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            addView(add, LinearLayout.LayoutParams(0, -2, 1f))
            addView(manage, LinearLayout.LayoutParams(0, -2, 1f))
        }, params())
        remember.setOnCheckedChangeListener { _, checked -> if (!checked) automatic.isChecked = false }
        automatic.setOnCheckedChangeListener { _, checked -> if (checked) remember.isChecked = true }
        if (current != null && choices.none { it.id == current }) {
            choices = listOf(IwaraAuthor(current, activity.getString(R.string.login_current), "")) + choices
        }
        dialog.setOnDismissListener { password.text.clear(); mail.text.clear() }
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        choose(selected)
        dialog.show()
        dialog.window?.setLayout(minOf(dp(420), activity.resources.displayMetrics.widthPixels - dp(24)), -2)
    }

    private fun choose(id: String?) {
        if (busy) return
        selected = id
        password.text.clear()
        remember.isChecked = id != null
        automatic.isChecked = id != null && id == current && api.automaticLogin()
        render()
    }

    private fun render() {
        val manual = selected == null
        title.setText(when {
            managing -> R.string.login_manage
            manual -> R.string.ui_3fc7937f766d
            else -> R.string.login_choose
        })
        row.removeAllViews()
        choices.forEach { account -> row.addView(tile(account)) }
        if (!managing && choices.isNotEmpty()) row.addView(tile(null))
        credentials.visibility = if (manual && !managing) View.VISIBLE else View.GONE
        options.visibility = if (managing) View.GONE else View.VISIBLE
        remember.visibility = if (manual || selected == current && saved.token(current.orEmpty()) == null) View.VISIBLE else View.GONE
        submit.visibility = if (managing) View.GONE else View.VISIBLE
        add.visibility = if (!manual && !managing) View.VISIBLE else View.GONE
        manage.visibility = if (choices.isNotEmpty()) View.VISIBLE else View.GONE
        manage.setText(if (managing) R.string.login_done else R.string.login_manage)
        status.setText(when {
            managing -> R.string.login_manage_hint
            !saved.persistent() -> R.string.login_memory_only
            manual -> R.string.login_save_hint
            else -> R.string.login_auto_hint
        })
    }

    private fun tile(user: IwaraAuthor?): View {
        val checked = !managing && selected == user?.id
        val label = user?.name?.ifBlank { user.username } ?: activity.getString(R.string.login_add)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = params(dp(86))
            isSelected = checked
            isFocusable = true
            contentDescription = listOfNotNull(label, user?.username?.takeIf { it.isNotBlank() }?.let { "@$it" },
                if (managing) activity.getString(R.string.login_remove) else null).joinToString(" ")
            val photo = FrameLayout(activity)
            val face: View = if (user != null && user.avatarUrl.isNotBlank()) ImageView(activity).apply {
                AvatarImages.bind(this, user.avatarUrl)
            } else text(if (user == null) "+" else label.ifEmpty { "?" }.let {
                it.substring(0, it.offsetByCodePoints(0, 1)).uppercase()
            }, 26, blue)
            face.background = surface(Color.rgb(232, 242, 252), 36).apply {
                if (checked) setStroke(dp(2), blue)
            }
            face.setPadding(dp(3), dp(3), dp(3), dp(3))
            photo.addView(face, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))
            if (checked || managing) photo.addView(text(if (managing) "−" else "✓", 15, Color.WHITE).apply {
                background = surface(if (managing) Color.rgb(186, 51, 73) else blue, 14)
            }, FrameLayout.LayoutParams(dp(23), dp(23), Gravity.TOP or Gravity.END))
            addView(photo, dp(72), dp(72))
            addView(text(label, 13, if (checked) blue else ink).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, params(dp(80), dp(24)))
            if (user != null && user.username.isNotBlank()) addView(text("@${user.username}", 11, muted).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, params(dp(80), dp(18)))
            setOnClickListener {
                if (!busy) {
                    if (managing && user != null) remove(user) else choose(user?.id)
                }
            }
        }
    }

    private fun remove(user: IwaraAuthor) {
        AlertDialog.Builder(activity).setTitle(R.string.login_remove)
            .setMessage(activity.getString(if (current == user.id) R.string.login_remove_active else R.string.login_remove_hint,
                user.username.takeIf { it.isNotBlank() }?.let { "@$it" } ?: user.name))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.login_remove) { _, _ ->
                saved.forget(user.id)
                if (user.id == current) {
                    dialog.dismiss()
                    signOut()
                } else {
                    choices = choices.filterNot { it.id == user.id }
                    if (choices.isEmpty()) managing = false
                    choose(choices.firstOrNull()?.id)
                }
            }.show()
    }

    private fun login() {
        if (busy || managing) return
        if (selected == null && (mail.text.isBlank() || password.text.isBlank())) {
            status.setText(R.string.ui_6e457c5f7922)
            return
        }
        busy = true
        submit.isEnabled = false
        submit.setText(R.string.ui_3f06ed8f8c38)
        dialog.setCancelable(false)
        listOf(mail, password, remember, automatic).forEach { it.isEnabled = false }
        api.loginAccount(selected, mail.text.toString(), password.text.toString(), remember.isChecked, automatic.isChecked) { result ->
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@runOnUiThread
                result.onSuccess {
                    dialog.dismiss()
                    signedIn(it)
                }.onFailure {
                    busy = false
                    dialog.setCancelable(true)
                    listOf(mail, password, remember, automatic, submit).forEach { view -> view.isEnabled = true }
                    submit.setText(R.string.ui_1e2df9c3075a)
                    if (it is AccountFailure && it.reason == R.string.account_expired) choose(null)
                    status.text = it.accountMessage(activity)
                }
            }
        }
    }

    fun close() = dialog.dismiss()
}
