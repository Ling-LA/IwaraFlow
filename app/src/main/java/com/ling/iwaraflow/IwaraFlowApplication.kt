package com.ling.iwaraflow

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import okhttp3.OkHttpClient

class IwaraFlowApplication : Application(), ImageLoaderFactory {
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .callFactory { OkHttpClient().routedFactory() }
        .build()

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLanguage.initialize(this)
    }

    override fun onCreate() {
        super.onCreate()
        SecureSessionStore.resetTemporaryOwner(this)
        AppLanguage.initialize(this)
        NavigationDiagnostics.install(this)
        registerActivityLifecycleCallbacks(PlaybackGuideNavigation)
        registerActivityLifecycleCallbacks(ClipboardLinkHandler())
        // 代理要在第一个网络请求之前就位，所以放在这里而不是等到首页。
        val prefs = AppPrefs(this)
        NetworkProxy.apply(prefs)
        Translator.onFailure = { NavigationDiagnostics.note(this, it) }
        // 翻译配置里有密钥，读它要走加密存储（Keystore 建主密钥有几十毫秒），
        // 放后台线程，别卡在启动路径上。翻译只有打开面板时才会用到，来得及。
        val translationGeneration = Translator.startupConfigurationGeneration()
        Thread({ runCatching { Translator.configureFromStartup(prefs.translation, translationGeneration) } }, "IwaraFlow-translation-config")
            .apply { isDaemon = true }.start()
    }
}
