package com.ling.iwaraflow

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckedTextView
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatTextView
import android.view.KeyEvent
import android.util.AttributeSet

private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()

/** A single focusable field with one dialog. Native View click handling supplies touch,
 * keyboard activation, sound and accessibility events without a second platform popup. */
internal class OptionField @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    AppCompatTextView(context, attrs) {
    var titleRes: Int = 0
        private set
    var labels: List<String> = emptyList()
        private set
    private var summaries: List<String> = emptyList()
    var selectedItemPosition = -1
        private set
    var onSelectionChanged: ((Int) -> Unit)? = null
    private var sheet: AlertDialog? = null

    constructor(context: Context, titleRes: Int, labels: List<String>, summaries: List<String> = labels) : this(context) {
        require(labels.size == summaries.size)
        this.titleRes = titleRes
        this.labels = labels
        this.summaries = summaries
        isEnabled = labels.isNotEmpty()
        if (isEnabled) setSelection(0)
    }

    init {
        setBackgroundResource(R.drawable.bg_input)
        minHeight = context.dp(48)
        gravity = Gravity.CENTER_VERTICAL
        textSize = 15f
        setTextColor(context.getColor(R.color.page_text))
        setPaddingRelative(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_option_down, 0)
        compoundDrawablePadding = context.dp(10)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = context.dp(5)
            bottomMargin = context.dp(5)
        }
        isFocusable = true
        setOnClickListener {
            if (isEnabled && labels.isNotEmpty() && sheet?.isShowing != true) {
                sheet = showOptions(context, context.getString(titleRes), labels, selectedItemPosition, ::setSelection)
                    .also { dialog -> dialog.setOnDismissListener { if (sheet === dialog) sheet = null } }
            }
        }
    }

    fun setSelection(index: Int) {
        if (labels.isEmpty()) return
        val next = index.takeIf { it in labels.indices } ?: 0
        if (selectedItemPosition == next) return
        selectedItemPosition = next
        text = summaries[next]
        contentDescription = context.getString(titleRes) + " · " + labels[next]
        onSelectionChanged?.invoke(next)
    }

    override fun getAccessibilityClassName(): CharSequence = android.widget.Spinner::class.java.name

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val step = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT -> 1
            else -> return super.onKeyDown(keyCode, event)
        }
        val next = selectedItemPosition + step
        if (!isEnabled || next !in labels.indices) return super.onKeyDown(keyCode, event)
        setSelection(next)
        return true
    }

    override fun onDetachedFromWindow() {
        sheet?.dismiss()
        super.onDetachedFromWindow()
    }
}

/** Full labels wrap, even at large font sizes. The ListView scrolls separately from title and cancel. */
internal fun showOptions(context: Context, title: String, labels: List<String>, current: Int,
                         onChoice: (Int) -> Unit): AlertDialog {
    val dialog = AlertDialog.Builder(context)
        .setTitle(title)
        .setSingleChoiceItems(OptionRows(context, labels, current), current) { d, index ->
            d.dismiss()
            onChoice(index)
        }
        .setNegativeButton(R.string.ui_2cd0f3be8738, null).show()
    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(context.getColor(R.color.page_accent))
    dialog.listView.apply {
        divider = null
        setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
        if (current > 0) setSelection(current)
    }
    return dialog
}

private class OptionRows(context: Context, labels: List<String>,
                         private val current: Int) :
    ArrayAdapter<String>(context, 0, labels) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val selected = current == position
        return (convertView as? CheckedTextView ?: CheckedTextView(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = context.dp(52)
            textSize = 15f
            setPaddingRelative(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
            compoundDrawablePadding = context.dp(10)
        }).apply {
            val label = getItem(position).orEmpty()
            val split = label.indexOfAny(charArrayOf('（', '('))
            text = if (split > 0 && label.last() in "）)") {
                val head = label.substring(0, split).trim()
                SpannableString(head + "\n" + label.substring(split + 1, label.lastIndex)).apply {
                    setSpan(RelativeSizeSpan(0.86f), head.length + 1, length, 0)
                    setSpan(ForegroundColorSpan(context.getColor(if (selected) R.color.page_accent else R.color.page_secondary)),
                        head.length + 1, length, 0)
                }
            } else label
            isChecked = selected
            setTextColor(context.getColor(if (selected) R.color.page_accent else R.color.page_text))
            setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            background = if (selected) GradientDrawable().apply {
                setColor(context.getColor(R.color.page_header))
                cornerRadius = context.dp(13).toFloat()
            } else null
            val icon = if (selected) R.drawable.ic_option_check else 0
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
        }
    }
}
