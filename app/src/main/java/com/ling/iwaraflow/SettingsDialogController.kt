package com.ling.iwaraflow

import android.app.Activity
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * 设置页面：按功能分组的滚动内容，加上常驻底部的保存 / 取消按钮。
 *
 * 从 [MainActivityV3] 里独立出来的一块：这三百行全是搭界面和存偏好，
 * 和页面的播放、导航、下载没有关系，混在同一个类里只会让那个类更难读。
 * 它只认几个回调：改了老片间隔要通知谁、保存之后要不要重拉列表、维护里那三个动作。
 */
class SettingsDialogController(
    private val activity: Activity,
    private val prefs: AppPrefs,
    /** 保存时读一次当前在哪个流：只有推荐流受“排除已看 / 老片穿插”影响。 */
    private val currentMode: () -> String,
    private val onClassicsChanged: (Int) -> Unit,
    /** 保存完了：[reload] 为 true 表示候选真的变了，要重拉列表，否则只刷新当前卡片。 */
    private val onSaved: (reload: Boolean) -> Unit,
    private val onSyncLikes: () -> Unit,
    private val onInterestManager: () -> Unit,
    private val onDiagnostics: () -> Unit,
    private val onCheckUpdate: () -> Unit
) {
    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    fun show() {
        val panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), dp(8)) }
        panel.addView(sectionTitle(UiText.text(R.string.ui_3d13868593ae, "界面语言")))
        val language = OptionField(activity, R.string.ui_3d13868593ae, AppLanguage.names).apply {
            setSelection(AppLanguage.codes.indexOf(AppLanguage.current).coerceAtLeast(0))
        }
        panel.addView(language)
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_d32d0173eba0, "界面和译文使用同一种语言。")
            textSize = 12f; setPadding(dp(4), 0, dp(4), dp(8))
        })
        panel.addView(sectionTitle(UiText.text(R.string.ui_1452deafc6d9, "推荐")))
        val skipSeen = CheckBox(activity).apply { text = UiText.text(R.string.ui_948dd6520461, "刷新推荐时排除已看视频"); isChecked = prefs.skipSeen }
        val skipSeenEverywhere = CheckBox(activity).apply {
            text = UiText.text(R.string.ui_98bd48fb8ff4, "「最新 / 流行 / 人气」也排除已看视频"); isChecked = prefs.skipSeenEverywhere
        }
        panel.addView(skipSeen)
        panel.addView(skipSeenEverywhere)
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_0b26dcb23527, "开启后，最新、流行和人气会跳过已看作品，遇到整页已看时会继续查找。")
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), dp(4), 0, dp(8))
        })
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_02e3884dbbb1, "开启后只在生成新的推荐列表时过滤历史记录，不会在滑动过程中连续自动跳过。"); textSize = 12f
            setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), 0, 0, dp(8))
        })
        val classicsValues = intArrayOf(0, 8, 12, 16, 24)
        val classicsNames = arrayOf(UiText.text(R.string.ui_93c311a43758, "不穿插老片"), UiText.text(R.string.ui_aef6194dd314, "每 8 条穿插一条老片"), UiText.text(R.string.ui_5764bf9f51b7, "每 12 条穿插一条老片"), UiText.text(R.string.ui_74e8ab0c62c3, "每 16 条穿插一条老片"), UiText.text(R.string.ui_f632d8f3344c, "每 24 条穿插一条老片"))
        val classics = OptionField(activity, R.string.option_classics, classicsNames.toList()).apply {
            setSelection(classicsValues.indexOf(prefs.classicsEvery).takeIf { it >= 0 } ?: 2)
        }
        panel.addView(classics)
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_cef9b544ea3f, "老片指点赞很高、发布超过一年的作品，随机插在每一组里的任意位置。避免短时间刷太多把新片刷没、后面越刷越旧，也避免一直碰不到历史上的高质量作品。")
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), dp(4), 0, dp(8))
        })
        val recommendDebug = CheckBox(activity).apply {
            text = UiText.text(R.string.ui_902f7ec589db, "显示推荐调试信息"); isChecked = prefs.recommendDebug
        }
        panel.addView(recommendDebug)
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_99282311e892, "打开后简介面板里会在「推荐理由」下面写清这条视频的分是怎么来的：来源 / 质量 / 新鲜度 / 画像 / 扰动各占多少、命中了哪些标签、来自哪一路召回。只用于调推荐算法，平时可以关着。")
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), dp(4), 0, dp(8))
        })
        panel.addView(sectionTitle(UiText.text(R.string.ui_44ce7ae909bb, "搜索")))
        val aiSearch = CheckBox(activity).apply {
            text = UiText.text(R.string.ui_59292c1e6d72, "AI 精准多语言匹配"); isChecked = prefs.aiSearchMatching
        }
        panel.addView(aiSearch)
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_5d337b560299, "开启且已配置 AI 翻译时，使用同一个模型核对搜索词的含义和通行译名。不确定的词保留原文，仍要求全部关键词命中；作者名保持原文搜索。可能额外消耗 token，付费模型可能产生费用。")
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), 0, dp(4), dp(8))
        })
        panel.addView(sectionTitle(UiText.text(R.string.ui_c3396195e91c, "播放")))
        val autoNext = CheckBox(activity).apply { text = UiText.text(R.string.ui_cad7f1f306c3, "播放完毕自动进入下一条"); isChecked = prefs.autoNext }
        val autoPip = CheckBox(activity).apply { text = UiText.text(R.string.ui_1e834b81deef, "切到后台时自动进入画中画"); isChecked = prefs.autoPip }
        val pauseIcon = CheckBox(activity).apply {
            text = UiText.text(R.string.ui_ecec525b6522, "暂停时显示播放三角"); isChecked = prefs.showPauseIndicator
        }
        val tapPause = CheckBox(activity).apply {
            text = UiText.text(R.string.ui_b95205038b3d, "点一下画面暂停播放"); isChecked = prefs.tapToPause
        }
        val preload = CheckBox(activity).apply { text = UiText.text(R.string.ui_85f7b7955753, "网络稳定时提前加载后续视频"); isChecked = prefs.preloadNext }
        panel.addView(preload)
        val preloadOnMetered = CheckBox(activity).apply {
            text = UiText.text(R.string.ui_d49fb9153edf, "移动 / 计量网络也预加载后续视频"); isChecked = prefs.preloadOnMetered
        }
        panel.addView(preloadOnMetered)
        panel.addView(autoNext); panel.addView(autoPip); panel.addView(pauseIcon); panel.addView(tapPause)
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_fe00d2833b31, "关掉后点一下画面不再暂停：只在「标题 / 标签 / 操作栏」和「进度条 / 快进后退 / 剩余时长」之间切换，播放和暂停状态均保持不变；暂停后也能单击切换界面，播放 / 暂停请点控件里的按钮。")
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), dp(4), 0, dp(8))
        })
        val skipValues = intArrayOf(5, 10, 15, 30, 60)
        val skipNames = skipValues.map { UiText.text(R.string.ui_d0466d6c68a8, "前进 / 后退 %1\$s 秒", it) }.toTypedArray()
        val skip = OptionField(activity, R.string.option_skip, skipNames.toList()).apply {
            setSelection(skipValues.indexOf(prefs.skipSeconds).takeIf { it >= 0 } ?: 2)
        }
        panel.addView(skip)
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_d4969ae435fc, "暂停时左下角的两个按钮一次跳多少秒。")
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), dp(4), 0, dp(8))
        })
        panel.addView(sectionTitle(UiText.text(R.string.ui_10ba647975fe, "分享链接")))
        val clipboardLinks = CheckBox(activity).apply {
            text = UiText.text(R.string.ui_d4cdd7fba40c, "打开应用时自动识别剪贴板中的 Iwara 链接")
            isChecked = prefs.autoOpenClipboardLinks
        }
        panel.addView(clipboardLinks)
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_7cfdec3eedbc, "复制视频或作者主页链接后打开应用即可跳转。同一次复制只打开一次；分享视频上划后继续推荐。")
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), dp(4), 0, dp(8))
        })
        panel.addView(sectionTitle(UiText.text(R.string.ui_1a974d873720, "默认清晰度")))
        val qualityValues = arrayOf("highest", "Source", "1080", "720", "540", "360")
        val qualityNames = arrayOf(UiText.text(R.string.ui_fca4a4b06d29, "最高可用 / 原画"), "Source", "1080p", "720p", "540p", "360p")
        val spinner = OptionField(activity, R.string.ui_1a974d873720, qualityNames.toList())
        spinner.setSelection(qualityValues.indexOf(prefs.defaultQuality).let { if (it >= 0) it else 0 }); panel.addView(spinner)

        panel.addView(sectionTitle(UiText.text(R.string.ui_97b31b5d63f5, "网络")))
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_bf267865f555, "Iwara 在部分地区无法直连。代理工具只开了本地端口、没开 VPN 模式时，可以让本应用自己走那个端口。")
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), 0, 0, dp(6))
        })
        val proxyTypes = arrayOf(NetworkProxy.TYPE_NONE, NetworkProxy.TYPE_HTTP, NetworkProxy.TYPE_SOCKS)
        val proxyNames = arrayOf(UiText.text(R.string.ui_f9af167c9a97, "不使用代理"), UiText.text(R.string.ui_fe51a8c86091, "HTTP 代理"), UiText.text(R.string.ui_13ec5f28e172, "SOCKS5 代理"))
        val proxyType = OptionField(activity, R.string.option_proxy, proxyNames.toList()).apply {
            setSelection(proxyTypes.indexOf(prefs.proxyType).coerceAtLeast(0))
        }
        val proxyHost = settingsInput(UiText.text(R.string.ui_eef2583229cc, "主机，例如 127.0.0.1"), prefs.proxyHost, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val proxyPort = settingsInput(UiText.text(R.string.ui_c010b3a046ca, "端口，例如 7890"), prefs.proxyPort.takeIf { it > 0 }?.toString().orEmpty(), InputType.TYPE_CLASS_NUMBER)
        panel.addView(proxyType); panel.addView(proxyHost); panel.addView(proxyPort)

        panel.addView(sectionTitle(UiText.text(R.string.ui_a52a08335185, "翻译")))
        panel.addView(TextView(activity).apply {
            text = UiText.text(R.string.ui_e2cd81196af2, "选择简介、评论和弹幕使用的翻译服务。默认的谷歌接口无需密钥，其他服务使用你填写的密钥。")
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), 0, 0, dp(6))
        })
        val translation = prefs.translation
        val providerIds = Translator.PROVIDERS.map { it.first }
        val providerSpinner = OptionField(activity, R.string.option_translation, Translator.PROVIDERS.map { it.second },
            Translator.PROVIDERS.map { (id, label) ->
                if (id == Translator.PROVIDER_OPENAI) activity.getString(R.string.option_ai_short)
                else label.substringBefore('（').substringBefore('(').trim()
            }).apply {
            setSelection(providerIds.indexOf(translation.provider).coerceAtLeast(0))
        }
        panel.addView(providerSpinner)
        val trKey = settingsInput(UiText.text(R.string.ui_7fa94cffadf6, "API Key / 密钥"), translation.key, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val trRegion = settingsInput(UiText.text(R.string.ui_ffdf20f81f6f, "区域（Azure，例如 eastasia，可留空）"), translation.region, InputType.TYPE_CLASS_TEXT)
        val trAppId = settingsInput("APP ID", translation.appId, InputType.TYPE_CLASS_TEXT)
        val trEndpoint = settingsInput(UiText.text(R.string.ui_a02e438695e3, "服务器地址，例如 https://libretranslate.com"), translation.endpoint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val trCustomUrl = settingsInput(UiText.text(R.string.ui_1a92d3345772, "请求地址模板，{text} 是原文、{target} 是目标语言"), translation.endpoint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val methodValues = arrayOf("GET", "POST")
        val trMethod = OptionField(activity, R.string.option_method, listOf(UiText.text(R.string.ui_9a4f338ad2fc, "GET 请求"), UiText.text(R.string.ui_b4f04f8947ed, "POST 请求"))).apply {
            setSelection(methodValues.indexOf(translation.customMethod.uppercase()).coerceAtLeast(0))
        }
        val trBody = settingsInput(UiText.text(R.string.ui_bf353341b0e6, "POST 请求体模板，例如 {\"q\":\"{text}\",\"target\":\"{target}\"}"), translation.customBody, InputType.TYPE_CLASS_TEXT, multiline = true)
        val trHeaders = settingsInput(UiText.text(R.string.ui_7d103db3e98b, "请求头，一行一个：Authorization: Bearer xxx"), translation.customHeaders, InputType.TYPE_CLASS_TEXT, multiline = true)
        val trResultPath = settingsInput(UiText.text(R.string.ui_01b46a720d5f, "译文字段路径，例如 data.translatedText（留空自动猜）"), translation.customResultPath, InputType.TYPE_CLASS_TEXT)
        val trLangPath = settingsInput(UiText.text(R.string.ui_46c5897981ea, "源语言字段路径（可留空）"), translation.customLangPath, InputType.TYPE_CLASS_TEXT)
        // AI 翻译：内置服务商只填 Key；选“自定义”才出现地址和模型名。
        val vendorIds = Translator.AI_VENDORS.map { it.id }
        val trAiVendor = OptionField(activity, R.string.option_ai, Translator.AI_VENDORS.map { it.name }).apply {
            setSelection(vendorIds.indexOf(translation.aiVendor).coerceAtLeast(0))
        }
        val trAiBase = settingsInput(UiText.text(R.string.ui_e23a12f5064b, "接口地址，例如 https://api.openai.com/v1（中转站填它给的地址）"), translation.endpoint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val trModel = settingsInput(UiText.text(R.string.ui_c7f138482eea, "模型名，例如 gpt-4o-mini、deepseek-chat、qwen-plus"), translation.model, InputType.TYPE_CLASS_TEXT)
        val trHint = TextView(activity).apply {
            textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(dp(4), dp(4), 0, dp(8))
        }
        val translationFields = listOf(trAiVendor, trAiBase, trKey, trModel, trRegion, trAppId, trEndpoint, trCustomUrl, trMethod, trBody, trHeaders, trResultPath, trLangPath)
        translationFields.forEach { panel.addView(it) }
        panel.addView(trHint)
        fun showTranslationFields(provider: String) {
            val vendor = Translator.vendor(vendorIds[trAiVendor.selectedItemPosition.coerceAtLeast(0)])
            val customVendor = vendor.id == Translator.AI_VENDOR_CUSTOM
            val visible: List<View> = when (provider) {
                Translator.PROVIDER_DEEPL -> listOf(trKey)
                Translator.PROVIDER_MICROSOFT -> listOf(trKey, trRegion)
                Translator.PROVIDER_BAIDU -> listOf(trAppId, trKey)
                Translator.PROVIDER_LIBRE -> listOf(trEndpoint, trKey)
                Translator.PROVIDER_OPENAI -> if (customVendor) listOf(trAiVendor, trAiBase, trKey, trModel) else listOf(trAiVendor, trKey)
                Translator.PROVIDER_CUSTOM -> listOf(trCustomUrl, trMethod, trBody, trHeaders, trResultPath, trLangPath)
                else -> emptyList()
            }
            translationFields.forEach { it.visibility = if (it in visible) View.VISIBLE else View.GONE }
            trHint.text = when (provider) {
                Translator.PROVIDER_GOOGLE -> UiText.text(R.string.ui_f6eed454a476, "走 translate.googleapis.com，在国内需要代理。")
                Translator.PROVIDER_DEEPL -> UiText.text(R.string.ui_01dd491522e5, "免费版 Key 以 :fx 结尾，会自动走 api-free.deepl.com。")
                Translator.PROVIDER_MICROSOFT -> UiText.text(R.string.ui_c0a05ac91bef, "Azure 门户里的 Translator 资源 Key；多区域资源可留空区域。")
                Translator.PROVIDER_BAIDU -> UiText.text(R.string.ui_09839e890664, "fanyi-api.baidu.com 的通用翻译，APP ID 和密钥在开放平台的开发者信息里。")
                Translator.PROVIDER_LIBRE -> UiText.text(R.string.ui_66a3e550c05a, "POST 到 <地址>/translate；公共服务器可能要 API Key。")
                Translator.PROVIDER_OPENAI ->
                    if (customVendor) UiText.text(R.string.ui_3fe8c15abf64, "任何兼容 OpenAI 聊天接口的中转站都能用：地址写到 /v1 为止即可（会自动补成 /chat/completions），模型名留空用 %1\$s。", Translator.DEFAULT_AI_MODEL)
                    else UiText.text(R.string.ui_508812b091bb, "只需填 %1\$s 的 API Key。接口 %2\$s，模型 %3\$s。", vendor.name, vendor.endpoint, vendor.model)
                else -> UiText.text(R.string.ui_9254c604679a, "返回 JSON 里译文在哪个字段用点分路径写，数字是数组下标；留空会按常见字段名猜。")
            }
        }
        trAiVendor.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                showTranslationFields(providerIds[providerSpinner.selectedItemPosition])
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        showTranslationFields(translation.provider)
        providerSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                showTranslationFields(providerIds[position])
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        panel.addView(sectionTitle(UiText.text(R.string.ui_7a3284660f34, "操作帮助")))
        panel.addView(actionRow(UiText.text(R.string.ui_9d6fbd39a6c3, "操作引导"), UiText.text(R.string.ui_08fe9d546019, "查看横屏 / 竖屏的三段长按、三连、加速和播放手势。")) { PlaybackGuideNavigation.open(activity) })
        panel.addView(actionRow(activity.getString(R.string.guide_title), activity.getString(R.string.guide_summary)) {
            ActivityGuide.show(activity)
        })
        panel.addView(sectionTitle(UiText.text(R.string.ui_21138f1b0642, "维护")))
        panel.addView(actionRow(UiText.text(R.string.ui_2100fbd17556, "数据与存储"), UiText.text(R.string.ui_06bc69f71ac5, "管理缓存、旧版收藏和兴趣备份，清理历史及推荐画像。")) {
            activity.startActivity(android.content.Intent(activity, DataManagementActivity::class.java))
        })
        val privateBrowsing = CheckBox(activity).apply {
            text = UiText.text(R.string.ui_ded50c885815, "不记录浏览与推荐行为（收藏仍可保存）"); isChecked = prefs.privateBrowsing
        }
        panel.addView(privateBrowsing)
        panel.addView(actionRow(UiText.text(R.string.ui_a127d69451d5, "同步点赞记录"), UiText.text(R.string.ui_c3b6b4750a2d, "把在网页端点过的赞补进“已看”，刷新推荐后生效。")) { onSyncLikes() })
        panel.addView(actionRow(UiText.text(R.string.ui_e0285eb76f70, "兴趣管理"), UiText.text(R.string.ui_9f54f9546732, "主动添加感兴趣或不感兴趣的标签，调整推荐机会；也可恢复已屏蔽内容。不影响主动搜索。")) { onInterestManager() })
        panel.addView(actionRow(UiText.text(R.string.ui_9167ee8b67db, "诊断信息"), UiText.text(R.string.ui_58accfe9d93d, "最近的异常、退出原因和加载线索、推荐质量指标，只存在本机，不会上传。")) {
            onDiagnostics()
        })

        panel.addView(sectionTitle(UiText.text(R.string.ui_31d713a6f810, "应用信息")))
        panel.addView(actionRow(UiText.text(R.string.ui_7f68ebad19ba, "检查更新"), UiText.text(R.string.ui_7148b5cbc09d, "检查新版本、查看更新说明并下载安装包。")) { onCheckUpdate() })
        panel.addView(actionRow(UiText.text(R.string.ui_52d25a9e30ba, "关于"), UiText.text(R.string.ui_053c1c1c8d6a, "版本、作者和 GitHub 项目地址。")) { AboutDialog.show(activity) })

        // 设置分组随页面滚动，保存 / 取消按钮固定在底部。
        for (i in 0 until panel.childCount) {
            val row = panel.getChildAt(i)
            if (row is CheckBox) {
                row.minHeight = dp(48)
                row.setTextColor(activity.getColor(R.color.page_text))
                row.buttonTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(activity.getColor(R.color.page_accent), activity.getColor(R.color.page_secondary)))
            } else if (row is TextView && row.tag != "section_heading" && row !is EditText) {
                row.setTextColor(activity.getColor(R.color.page_secondary))
                row.setLineSpacing(dp(2).toFloat(), 1f)
            }
        }
        PageLayout.styleSections(panel)
        val scroll = ScrollView(activity).apply {
            addView(panel)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1f
            )
        }
        // 取消 / 保存放在滚动区下面、弹窗自己的一栏里，常驻底部，不随内容滚走，
        // 也不依赖 AlertDialog 的按钮栏（内容一高它就被挤出屏幕）。
        val cancel = dialogTextButton(UiText.text(R.string.ui_2cd0f3be8738, "取消"))
        val save = dialogTextButton(UiText.text(R.string.ui_a3030bf8f16d, "保存")).apply {
            id = R.id.settingsSave
            setBackgroundResource(R.drawable.bg_option_save)
            setTextColor(activity.getColor(R.color.page_surface))
            minWidth = dp(100)
        }
        val buttonBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(6))
            addView(cancel); addView(save)
        }
        val divider = View(activity).apply {
            setBackgroundColor(activity.getColor(R.color.page_border))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll); addView(divider); addView(buttonBar)
        }
        val page = PageLayout(activity, UiText.text(R.string.ui_df3d58c7d84b, "设置"))
        page.body.addView(content, LinearLayout.LayoutParams(-1, -1))
        cancel.setOnClickListener { activity.finish() }
        save.setOnClickListener {
            val newType = proxyTypes[proxyType.selectedItemPosition]
            val newHost = proxyHost.text.toString().trim()
            val newPort = proxyPort.text.toString().trim().toIntOrNull() ?: 0
            if (newType != NetworkProxy.TYPE_NONE && NetworkProxy.proxyFor(newType, newHost, newPort) == null) {
                Toast.makeText(activity, UiText.text(R.string.ui_afc70d65e640, "代理主机或端口不完整，请修正后保存；本次设置尚未保存"), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val proxyChanged = newType != prefs.proxyType || newHost != prefs.proxyHost || newPort != prefs.proxyPort
            // 只有“排除已看视频”和“老片穿插”会改变推荐候选，也只有推荐流受它们影响；
            // 其它几项重拉一遍列表只会把用户刷到一半的位置冲掉。
            val newClassics = classicsValues[classics.selectedItemPosition]
            val feedMode = currentMode()
            val reloadFeed = (feedMode == "recommend" &&
                (prefs.skipSeen != skipSeen.isChecked || prefs.classicsEvery != newClassics)) ||
                (feedMode in BrowseCatalogState.MODES && feedMode != "following" && prefs.skipSeenEverywhere != skipSeenEverywhere.isChecked)
            prefs.classicsEvery = newClassics; onClassicsChanged(newClassics)
            prefs.skipSeen = skipSeen.isChecked; prefs.autoNext = autoNext.isChecked; prefs.autoPip = autoPip.isChecked
            prefs.skipSeenEverywhere = skipSeenEverywhere.isChecked
            prefs.recommendDebug = recommendDebug.isChecked
            prefs.autoOpenClipboardLinks = clipboardLinks.isChecked
            prefs.preloadNext = preload.isChecked
            prefs.preloadOnMetered = preloadOnMetered.isChecked
            prefs.privateBrowsing = privateBrowsing.isChecked
            prefs.showPauseIndicator = pauseIcon.isChecked
            prefs.tapToPause = tapPause.isChecked
            prefs.skipSeconds = skipValues[skip.selectedItemPosition]
            prefs.defaultQuality = qualityValues[spinner.selectedItemPosition]
            prefs.proxyType = newType; prefs.proxyHost = newHost; prefs.proxyPort = newPort
            if (proxyChanged) {
                NetworkProxy.apply(prefs)
                PlayableVideoGate.clearProcessCache()
            }
            val provider = providerIds[providerSpinner.selectedItemPosition]
            val newTranslation = TranslationConfig(
                provider = provider,
                key = trKey.text.toString().trim(),
                region = trRegion.text.toString().trim(),
                appId = trAppId.text.toString().trim(),
                endpoint = when (provider) {
                    Translator.PROVIDER_CUSTOM -> trCustomUrl
                    Translator.PROVIDER_OPENAI -> trAiBase
                    else -> trEndpoint
                }.text.toString().trim(),
                customMethod = methodValues[trMethod.selectedItemPosition],
                customBody = trBody.text.toString(),
                customHeaders = trHeaders.text.toString(),
                customResultPath = trResultPath.text.toString().trim(),
                customLangPath = trLangPath.text.toString().trim(),
                model = trModel.text.toString().trim(),
                aiVendor = vendorIds[trAiVendor.selectedItemPosition.coerceAtLeast(0)]
            )
            prefs.aiSearchMatching = aiSearch.isChecked
            prefs.translation = newTranslation
            Translator.configure(newTranslation)
            Toast.makeText(activity, UiText.text(R.string.ui_bd03c0aad701, "设置已保存"), Toast.LENGTH_SHORT).show()
            activity.setResult(Activity.RESULT_OK)
            // 网络路径变了，之前失败的请求要重新来。
            onSaved(reloadFeed || proxyChanged)
            val selectedLanguage = AppLanguage.codes[language.selectedItemPosition]
            if (selectedLanguage != AppLanguage.current) AppLanguage.select(selectedLanguage)
        }

    }

    /** 和 AlertDialog 按钮栏同款的文字按钮，给自己摆的底栏用。 */
    private fun dialogTextButton(label: String) = TextView(activity).apply {
        text = label; textSize = 14f; setTypeface(null, android.graphics.Typeface.BOLD)
        setTextColor(activity.getColor(R.color.page_accent)); gravity = android.view.Gravity.CENTER
        minHeight = dp(48); setPadding(dp(16), 0, dp(16), 0)
        isClickable = true; isFocusable = true
        background = with(android.util.TypedValue()) {
            activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, this, true)
            ContextCompat.getDrawable(activity, resourceId)
        }
    }

    private fun settingsInput(hint: String, value: String, inputType: Int, multiline: Boolean = false) = EditText(activity).apply {
        this.hint = hint; setText(value)
        this.inputType = if (multiline) inputType or InputType.TYPE_TEXT_FLAG_MULTI_LINE else inputType
        setSingleLine(!multiline)
        // setSingleLine 会覆盖掉密码遮罩：密钥类的输入框要再装回圆点显示。
        if (inputType and InputType.TYPE_MASK_VARIATION == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
        }
        if (multiline) { minLines = 2; maxLines = 5 }
        setTextColor(UiPalette.resolve(context, 0xFF17324A.toInt())); setHintTextColor(activity.getColor(R.color.page_secondary))
        minHeight = dp(48); textSize = 15f
        background = ContextCompat.getDrawable(activity, R.drawable.bg_input)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(6) }
    }

    /**
     * 设置页里的一行“动作”。点了立刻执行，不等“保存”——它们本来就不是开关。
     * 也不关闭设置页：关掉的话，用户刚勾上还没保存的选项就白勾了。
     */
    private fun actionRow(title: String, subtitle: String, onClick: () -> Unit): View =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(dp(4), dp(10), dp(4), dp(10))
            addView(TextView(context).apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_option_next, 0)
                text = title; textSize = 15f; setTextColor(activity.getColor(R.color.page_accent))
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            addView(TextView(context).apply {
                text = subtitle; textSize = 12f; setTextColor(UiPalette.resolve(context, 0xFF607D93.toInt())); setPadding(0, dp(2), 0, 0)
            })
            setOnClickListener { onClick() }
        }

    private fun sectionTitle(text: String) = TextView(activity).apply {
        tag = "section_heading"
        this.text = text; setTextColor(UiPalette.resolve(context, 0xFF285C7B.toInt())); textSize = 18f; setPadding(0, dp(12), 0, dp(4)); setTypeface(null, android.graphics.Typeface.BOLD)
    }

    companion object {
        /** 设置弹窗内容区最高占屏幕的比例，超出的部分滚动看。 */
        const val SCROLL_FRACTION = 0.42f
    }
}
