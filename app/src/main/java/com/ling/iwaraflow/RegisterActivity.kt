package com.ling.iwaraflow

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Executors

class RegisterActivity : AppCompatActivity() {
    private val client = RegistrationClient()
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var page: PageLayout
    private lateinit var panel: LinearLayout
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private var activation = false
    private var busy = false
    private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        page = PageLayout(this, getString(R.string.ui_2ddbec5e3c0d))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { visibility = View.GONE }
        page.body.addView(progress, LinearLayout.LayoutParams(-1, page.dp(4)))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel = page.card()
        status = page.text("", 14f).apply {
            setPadding(page.dp(22), page.dp(6), page.dp(22), page.dp(16))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(panel)
        content.addView(status)
        page.scroll(content)
        if (savedInstanceState?.getBoolean("activation") == true) activationStep() else emailStep()
    }

    private fun field(label: Int, kind: Int = InputType.TYPE_CLASS_TEXT): EditText = EditText(this).apply {
        hint = getString(label)
        inputType = kind
        setSingleLine(true)
        setTextColor(getColor(R.color.page_text))
        setHintTextColor(getColor(R.color.page_secondary))
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        minHeight = page.dp(50)
        panel.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    private fun action(label: Int, click: () -> Unit) = Button(this).apply {
        setText(label)
        isAllCaps = false
        setOnClickListener { if (!busy) click() }
        panel.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = page.dp(8) })
    }

    private fun <T> perform(task: () -> T, failed: () -> Unit = {}, done: (T) -> Unit) {
        if (busy) return
        val ticket = ++generation
        fun pending(value: Boolean) {
            busy = value
            progress.visibility = if (value) View.VISIBLE else View.GONE
            for (i in 0 until panel.childCount) panel.getChildAt(i).isEnabled = !value
        }
        pending(true)
        status.text = ""
        io.execute {
            val result = runCatching(task)
            runOnUiThread {
                if (isFinishing || isDestroyed || ticket != generation) return@runOnUiThread
                pending(false)
                result.onSuccess(done).onFailure {
                    failed()
                    status.text = it.accountMessage(this)
                }
            }
        }
    }

    private fun emailStep() {
        activation = false
        panel.removeAllViews()
        status.text = ""
        panel.addView(page.text(getString(R.string.signup_first), 16f))
        val email = field(R.string.ui_d6c176d5c424, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val image = ImageView(this).apply {
            contentDescription = getString(R.string.signup_refresh)
            isFocusable = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.WHITE)
            visibility = View.GONE
        }
        panel.addView(image, LinearLayout.LayoutParams(-1, page.dp(84)))
        val answer = field(R.string.signup_answer, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        var captcha: RegistrationClient.Captcha? = null
        fun reset() {
            captcha = null
            answer.text.clear()
            image.visibility = View.GONE
            image.setImageDrawable(null)
        }
        fun refresh() {
            reset()
            perform(client::captcha) {
                captcha = it
                image.setImageBitmap(it.bitmap)
                image.visibility = View.VISIBLE
            }
        }
        image.setOnClickListener { if (!busy) refresh() }
        panel.addView(page.action(getString(R.string.signup_refresh)) { if (!busy) refresh() })
        action(R.string.signup_send) {
            val mail = email.text.toString().trim()
            val code = answer.text.toString().trim()
            val challenge = captcha
            if (challenge == null) refresh()
            else if (code.isBlank() || !android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches())
                status.setText(R.string.signup_email_error)
            else perform({ client.register(mail, challenge, code) }, ::reset) {
                activationStep()
                status.setText(R.string.signup_sent)
            }
        }
        panel.addView(page.action(getString(R.string.signup_already)) { if (!busy) activationStep() })
        panel.addView(page.action(getString(R.string.signup_fallback)) {
            if (!busy) startActivity(Intent(this, WebRegistrationActivity::class.java))
        })
        refresh()
    }

    private fun activationStep() {
        activation = true
        panel.removeAllViews()
        status.text = ""
        panel.addView(page.text(getString(R.string.signup_second), 16f))
        val link = field(R.string.signup_link, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val name = field(R.string.signup_display)
        val username = field(R.string.signup_username, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        panel.addView(page.text(getString(R.string.signup_invalid_profile), 13f))
        fun secret(label: Int) = field(label, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            .apply { transformationMethod = PasswordTransformationMethod.getInstance() }
        val password = secret(R.string.ui_a621ab606db2)
        val repeat = secret(R.string.signup_repeat)
        action(R.string.signup_activate) {
            val parsed = ActivationLink.parse(link.text.toString())
            val display = name.text.toString().trim()
            val user = username.text.toString().trim()
            val pass = password.text.toString()
            when {
                parsed == null -> link.error = getString(R.string.signup_invalid_link)
                pass != repeat.text.toString() -> repeat.error = getString(R.string.signup_mismatch)
                else -> perform({ client.activate(parsed, display, user, pass) }) {
                    link.text.clear()
                    password.text.clear()
                    repeat.text.clear()
                    Toast.makeText(this, R.string.signup_success, Toast.LENGTH_LONG).show()
                    setResult(RESULT_OK)
                    finish()
                }
            }
        }
        panel.addView(page.action(getString(R.string.signup_back)) { if (!busy) emailStep() })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("activation", activation)
    }

    override fun onDestroy() {
        generation++
        io.shutdownNow()
        client.close()
        super.onDestroy()
    }
}

/** Optional fallback when the service requires its interactive web verification. */
class WebRegistrationActivity : AppCompatActivity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_register)
        web = findViewById(R.id.registerWeb)
        val progress = findViewById<ProgressBar>(R.id.registerProgress)
        val status = findViewById<TextView>(R.id.registerStatus)
        findViewById<View>(R.id.registerBack).setOnClickListener { finish() }
        findViewById<View>(R.id.registerOpenBrowser).setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(web.url ?: REGISTER_URL))) }
        }
        web.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (!request.isForMainFrame) return false
                if (url.scheme == "https" && (url.host == "iwara.tv" || url.host.orEmpty().endsWith(".iwara.tv"))) return false
                if (request.hasGesture() && url.scheme == "https") runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                status.text = UiText.text(R.string.ui_7e3770588c90, "在官网页面填写邮箱完成注册，到邮箱确认并设好密码后，回到登录窗口登录。")
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })
        if (savedInstanceState == null) web.loadUrl(REGISTER_URL) else web.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    companion object {
        const val REGISTER_URL = "https://www.iwara.tv/register"
    }
}
