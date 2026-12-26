# IwaraFlow Web

[打开网页版](https://ling-la.github.io/IwaraFlow/) · [回到主项目](../README.md)

## 连接 Iwara

网页托管在 GitHub Pages，浏览器直接访问 Iwara。打开网页后若能看到推荐视频，即可直接使用。若提示连接失败，可按以下步骤操作。

1. 确认当前网络可以访问 [Iwara 官网](https://www.iwara.tv/)。如果官网要求验证，请先完成验证。
2. 如果浏览器限制跨域访问，在支持用户脚本的浏览器中安装脚本管理器，例如 [Tampermonkey](https://www.tampermonkey.net/)。
3. 阅读[助手源码](src/iwara-flow.user.js)，安装 [IwaraFlow 连接助手](https://ling-la.github.io/IwaraFlow/iwara-flow.user.js)，确认浏览器已允许脚本在此页面运行。
4. 刷新网页版。打开「设置 → 网络设置」，查看是否显示「已启用连接助手」。

助手只在本项目的 Pages 播放页运行，只向 Iwara 域名请求数据。它不能代替官网验证或改变账号的访问权限。手机浏览器如果既限制跨域请求又不支持用户脚本，网页可打开，但无法获取在线内容。此时可换用支持脚本的浏览器或 [Android 版](https://github.com/Ling-LA/IwaraFlow/releases/latest)。

## 使用

- 电脑端左侧是视频、弹幕输入和互动按钮，右侧是作者、弹幕列表和接下来播放的作品。空格暂停或继续，上下方向键或滚轮切换视频，左右方向键调进度，F 全屏，M 静音，/ 搜索。
- 手机端上下滑动切换作品，横向滑动快进或后退。双击点赞，长按画面中部或点赞按钮 1.5 秒触发三连。长按画面上方调整推荐，长按下方临时加速。
- 「关注」显示作者头像和动态。「发现」左侧最新、右侧人气。搜索可按视频名、标签或作者筛选。
- 登录后可使用点赞、关注、好友、评论回复、官方收藏夹和投稿。短按星标切换浏览器收藏，长按选择官方收藏夹。下载使用浏览器打开当前清晰度的下载地址。网页版不读取设备视频库。
- 在「设置 → 兴趣管理」添加手动偏好、调整系统权重或屏蔽标签。「已屏蔽」可恢复。开关自动连播、播放速度、画中画、弹幕和翻译可按需调整。

## 数据与兼容性

- 无自建服务器和公共代理。密码仅在登录时提交给 Iwara。登录令牌和用户填写的翻译密钥仅存于当前浏览器标签页的会话存储，退出登录会清除。请在可信设备使用，不要共享备份。
- 历史、偏好、收藏、草稿和学习记录在浏览器 IndexedDB 中按账号区分。不同浏览器及 Android 设备不自动同步这些数据。可在设置中导出和恢复网页端 JSON 备份，备份不包含令牌、草稿、视频文件或翻译密钥。
- 选择翻译服务后，请求内容将发给该服务。默认使用 Google 翻译，目标跟随界面语言。可关闭自动翻译。不是每个服务都接受来自浏览器的请求。网页提供 Google、DeepL、Azure、LibreTranslate、OpenAI 兼容服务及自定义 GET 地址，原生版的百度签名和完整自定义请求模板暂未移植。
- 画中画、后台播放、自动播放、视频格式、文件上传及下载行为取决于浏览器、脚本管理器和站点策略。网页没有 Android 系统悬浮窗、系统下载管理、后台上传服务和独立代理设置。网页界面提供中、英、日、韩选项，部分提示保留中文。
- 推荐使用相同评分规则。偏好、已看列表、随机抽样、列表响应速度和登录状态会影响实际顺序。加载失败不会计为负反馈。

## 开发和发布

在 web 目录使用 JDK 21 和 Node.js 24 或更新版本。无需 Android SDK。

```sh
npm ci
npm run build
npm test
python -m http.server 4478 --bind 127.0.0.1 --directory dist
```

另开终端在 web 目录执行 `CHANNEL=chrome node tests/browser.mjs`，Windows PowerShell 可先设置 `$env:CHANNEL='msedge'`。浏览器回归使用 Android 项目的中性测试片段和模拟接口，不会登录或修改真实账号。

`build.mjs` 将 Android 的 RecommendationRanker、RecommendationCandidate、PreferenceProfile、ContentInterest、SeasonalInterest、SearchQuery 等源码和 RecommendationEngine、HistoryStore、WatchInteractionTracker 的共享计算段编译为 Kotlin/JS。`src/Bridge.kt` 适配时钟、集合、存储与浏览器数据结构。`src/library.js` 负责异步网络调度及个人数据。若 Android 源码结构变化导致共享片段定位失败，构建会停止，以免悄悄切换算法。

[Pages 工作流](../.github/workflows/pages.yml)在主分支相关文件变化时构建、测试并发布，仅上传 `web/dist` 的静态文件，构建产物保留一天。
