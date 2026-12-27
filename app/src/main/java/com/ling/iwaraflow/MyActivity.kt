package com.ling.iwaraflow

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MyActivity : AppCompatActivity() {
    private lateinit var api: IwaraApi
    private lateinit var status: TextView
    private lateinit var listAdapter: AuthorVideoListAdapter
    private val videos = mutableListOf<VideoItem>()
    private var me: IwaraAuthor? = null
    private var activeProfile: MyProfile? = null
    private var profileRequest = 0
    private var refreshOnReturn = false
    private var page = 0
    private var loading = false
    private var more = true
    private var generation = 0
    private var refreshAfterUpload = false
    private var descriptionExpanded = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_my)
        api = IwaraApi(this)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        status = findViewById(R.id.authorStatus)
        findViewById<View>(R.id.walletAction).setOnClickListener {
            if (activeProfile?.isCurrent(api.currentLoginId()) == true) {
                startActivity(Intent(this, WuraActivity::class.java))
            } else loadProfile()
        }
        findViewById<View>(R.id.authorBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.authorName).text = UiText.text(R.string.ui_7f1d9dd04cd1, "我的")
        findViewById<TextView>(R.id.authorShare).apply {
            text = UiText.text(R.string.ui_9e07e3c0532d, "上传")
            contentDescription = UiText.text(R.string.ui_0b58562cdfb7, "上传视频")
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_profile_upload, 0, 0, 0)
            setOnClickListener {
                refreshAfterUpload = true
                startActivity(Intent(this@MyActivity, UploadActivity::class.java))
            }
        }
        findViewById<TextView>(R.id.followButton).apply {
            text = UiText.text(R.string.ui_9dccba0eafbb, "我的关注"); isEnabled = false
            setOnClickListener { relation(false) }
        }
        findViewById<TextView>(R.id.friendButton).apply {
            text = UiText.text(R.string.ui_71ad32522ddf, "我的粉丝"); isEnabled = false
            setOnClickListener { relation(true) }
        }
        findViewById<View>(R.id.profileFavoritesButton).apply {
            visibility = View.VISIBLE
            setOnClickListener { PageNavigation.saved(this@MyActivity, SavedVideosActivity.KIND_FAVORITES) }
        }
        findViewById<TextView>(R.id.authorDescription).apply {
            visibility = View.GONE
            setOnClickListener {
                descriptionExpanded = !descriptionExpanded
                maxLines = if (descriptionExpanded) Int.MAX_VALUE else 3
            }
        }
        listAdapter = AuthorVideoListAdapter(videos) { item ->
            val user = me ?: return@AuthorVideoListAdapter
            startActivity(Intent(this, AuthorActivity::class.java)
                .putExtra(AuthorActivity.EXTRA_ID, user.id).putExtra(AuthorActivity.EXTRA_USERNAME, user.username)
                .putExtra(AuthorActivity.EXTRA_NAME, user.name).putExtra(AuthorActivity.EXTRA_AVATAR_URL, user.avatarUrl)
                .putExtra("open_work_id", item.id))
        }
        findViewById<RecyclerView>(R.id.authorVideos).apply {
            layoutManager = LinearLayoutManager(this@MyActivity)
            adapter = listAdapter
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                    if (dy != 0 && descriptionExpanded) {
                        descriptionExpanded = false
                        findViewById<TextView>(R.id.authorDescription).maxLines = 3
                    }
                    if ((view.layoutManager as LinearLayoutManager).findLastVisibleItemPosition() >= videos.size - 5) loadPage()
                }
            })
        }
        if (!api.isLoggedIn()) {
            status.text = UiText.text(R.string.ui_1ff82bfd157a, "请先在主页登录 Iwara")
            status.setOnClickListener { PageNavigation.home(this) }
        } else loadProfile()
    }

    private fun loadProfile() {
        val ticket = ++profileRequest
        if (me == null) {
            status.text = UiText.text(R.string.ui_229bc6063d92, "正在读取个人主页…")
            status.setOnClickListener(null)
        }
        api.myProfile { result -> runOnUiThread {
            if (isFinishing || isDestroyed || ticket != profileRequest) return@runOnUiThread
            result.onSuccess { profile ->
                if (!profile.isCurrent(api.currentLoginId())) { finish(); return@runOnUiThread }
                val firstLoad = me == null
                if (!firstLoad && me?.id != profile.author.id) { recreate(); return@runOnUiThread }
                bindProfile(profile.author)
                bindWallet(profile)
                if (firstLoad) loadPage()
            }.onFailure {
                if (me == null) {
                    status.text = UiText.text(R.string.ui_3858488b86ec, "个人主页读取失败，点击重试")
                    status.setOnClickListener { loadProfile() }
                } else {
                    findViewById<TextView>(R.id.walletAmount).setText(R.string.wallet_dash)
                }
            }
        } }
    }

    internal fun bindWallet(profile: MyProfile) {
        activeProfile = profile
        findViewById<View>(R.id.walletCard).visibility = View.VISIBLE
        findViewById<TextView>(R.id.walletAmount).text = profile.balance?.wuraNumber() ?: getString(R.string.wallet_dash)
    }

    internal fun bindProfile(user: IwaraAuthor) {
        me = user
        findViewById<TextView>(R.id.authorName).text = user.name
        findViewById<TextView>(R.id.authorUsername).text = UiText.handle(user.username)
        findViewById<TextView>(R.id.authorDescription).apply {
            text = user.description.takeUnless { it.trim().equals("null", true) }.orEmpty()
            visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        }
        AvatarImages.bind(findViewById(R.id.authorAvatar), user.avatarUrl)
        findViewById<View>(R.id.followButton).isEnabled = true
        findViewById<View>(R.id.friendButton).isEnabled = true
    }

    private fun relation(followers: Boolean) {
        val user = me ?: return
        startActivity(Intent(this, FollowingActivity::class.java).putExtra("user_id", user.id).putExtra("followers", followers))
    }

    override fun onResume() {
        super.onResume()
        if (refreshOnReturn) {
            refreshOnReturn = false
            if (activeProfile?.isCurrent(api.currentLoginId()) == false) {
                findViewById<View>(R.id.walletCard).visibility = View.GONE
                recreate()
                return
            }
            if (me != null) loadProfile()
        }
        if (refreshAfterUpload && me != null) {
            refreshAfterUpload = false
            generation++
            val count = videos.size
            videos.clear(); listAdapter.notifyItemRangeRemoved(0, count)
            page = 0; more = true; loading = false
            loadPage()
        }
    }

    override fun onStop() {
        refreshOnReturn = true
        super.onStop()
    }

    private fun loadPage() {
        val user = me ?: return
        if (loading || !more) return
        loading = true
        status.text = if (videos.isEmpty()) UiText.text(R.string.ui_f33669a2ee38, "正在读取我的作品…") else UiText.text(R.string.ui_a41703a9ce79, "作品 %1\$s 条 · 正在加载…", videos.size)
        status.setOnClickListener(null)
        val requestGeneration = generation
        api.getAuthorVideoPage(user.id, page, 36) { result -> runOnUiThread {
            if (isFinishing || isDestroyed || generation != requestGeneration) return@runOnUiThread
            loading = false
            result.onSuccess { batch ->
                val fresh = batch.videos.distinctBy { it.id }.filter { incoming -> videos.none { it.id == incoming.id } }
                val start = videos.size
                videos += fresh; listAdapter.notifyItemRangeInserted(start, fresh.size)
                page++; more = fresh.isNotEmpty() && (batch.total < 0 || videos.size < batch.total)
                status.text = worksStatus(videos.size, more)
            }.onFailure { status.text = UiText.text(R.string.ui_d598717ad517, "作品加载失败，点击重试"); status.setOnClickListener { loadPage() } }
        } }
    }

    override fun onDestroy() { api.close(); super.onDestroy() }

    companion object {
        internal fun worksStatus(count: Int, more: Boolean) = if (count == 0) UiText.text(R.string.ui_09a563b6233e, "暂无上传视频")
            else UiText.text(R.string.ui_c61bfd9412a0, "作品 %1\$s 条", count) + if (more) UiText.text(R.string.ui_f8c598f6c605, " · 下滑继续加载") else ""
    }
}
