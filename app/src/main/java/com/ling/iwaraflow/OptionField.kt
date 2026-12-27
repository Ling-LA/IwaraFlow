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
import androidx.appcompat.widget.AppCompatSpinner

private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()

/** A full-width field. Dialog mode keeps platform drag gestures from opening a second popup. */
internal class OptionField(
    context: Context,
    val titleRes: Int,
    private val labels: List<String>,
    summaries: List<String> = labels
) : AppCompatSpinner(context, MODE_DIALOG) {
    private var sheet: AlertDialog? = null

    init {
        require(summaries.size == labels.size)
        prompt = context.getString(titleRes)
        setBackgroundResource(R.drawable.bg_input)
        setPadding(0, 0, 0, 0)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = context.dp(5)
            bottomMargin = context.dp(5)
        }
        adapter = OptionRows(context, summaries, field = true)
    }

    override fun performClick(): Boolean {
        if (!isEnabled || labels.isEmpty()) return false
        if (sheet?.isShowing != true) {
            // Spinner.performClick would also open the stock picker. Emit the standard
            // accessibility event and sound once for our custom single-choice dialog.
            playSoundEffect(android.view.SoundEffectConstants.CLICK)
            sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED)
            sheet = showOptions(context, context.getString(titleRes), labels, selectedItemPosition) {
                setSelection(it)
            }.also { it.setOnDismissListener { sheet = null } }
        }
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.contentDescription = listOfNotNull(prompt, selectedItem).joinToString(" · ")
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
                         private val current: Int = -1, private val field: Boolean = false) :
    ArrayAdapter<String>(context, 0, labels) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val selected = current == position
        return (convertView as? CheckedTextView ?: CheckedTextView(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = context.dp(if (field) 48 else 52)
            textSize = 15f
            setPaddingRelative(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
            compoundDrawablePadding = context.dp(10)
            if (field) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }).apply {
            val label = getItem(position).orEmpty()
            val split = label.indexOfAny(charArrayOf('（', '('))
            text = if (!field && split > 0 && label.last() in "）)") {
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
            val icon = when {
                field -> R.drawable.ic_option_down
                selected -> R.drawable.ic_option_check
                else -> 0
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
        }
    }
}
