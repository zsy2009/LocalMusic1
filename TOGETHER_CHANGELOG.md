# Together V1.0 候选版本变更记录

## MusicCloud 2.2.3 Beta

- Android 版本升至 `2.2.3`（`versionCode 38`，保留 `Beta` 标识）。
- 全量排查并统一全应用主题配色：所有 `LinearProgressIndicator`（应用更新、封面缓存、歌曲下载、迷你播放器）与 `SeekBar` 的进度色及底轨色均改为基于当前主题主色（`music_primary`）同色系透明度派生；更新下载与歌曲下载前台通知接入当前主题色；补齐歌曲排序 `MaterialRadioButton`、曲库与播放页 `⋮` 弹出菜单（`NativeViews.Popup`）、输入框文本选中高亮与光标手柄、筛选 `Chip` 与底部导航按压水波纹、`ListView` 点击水波纹及窗口背景的动态主题色绑定。

## MusicCloud 2.2.2 Beta

- Android 版本升至 `2.2.2`（`versionCode 37`，保留 `Beta` 标识）。
- 修复 `MusicCloudDialogBuilder` 中长内容弹窗在底部按钮纵向堆叠时被 AppCompat `ButtonBarLayout` `16dp` 最小高度截断的问题，收紧 `TogetherDialog` 面板高度比例至 `56%`（上限 `440dp`），并在 `AppUpdates` 中支持 Markdown 排版展示更新说明；新增三按钮长弹窗防截断回归单测（Android 全量测试增至 40 项）。

## MusicCloud 2.2.1 Beta

- Android 版本升至 `2.2.1`（`versionCode 36`，保留 `Beta` 标识）。
- 重构 `TogetherDialog` 为顶部固定 + 中间独立滚动视口 + 底部单排固定操作栏：队列采用与曲库一致的原生封面双行列表与当前曲目高亮、支持一键定位当前歌曲；聊天采用按时间正序的原生气泡对话流、底部常驻输入栏与快捷表情条，并支持「↓ 最新消息」悬浮回底与未读计数；曲库点歌菜单明确区分「点歌（排到队尾）」「下一首插播」「立即播放」。
- `NativeViews` 统一封装 `styleSeekBar`、`linearProgress`、`circularProgress`，修复播放页 `SeekBar`、应用内更新、封面缓存、歌曲下载与登录加载圈在切换主题色后残留默认绿色的问题，并补充 2 项主题色与房间 UI 单元测试（Android 全量测试增至 39/39）。

## MusicCloud 2.2.0 Beta

- `e355cbf` 合入 2.1.11 的主题和播放恢复修复。保留房间播放入口。
- `7fe6f8c` Android 版本码 35，兼容现有三段数字版本校验，产品界面标注 Beta。两端新增玩法与规则、按权限显示的操作、投票门槛与创建引导。
- `e086de5` 家庭 HTTPS 进程支持仅更新程序，提供 Nginx 配置差异预览、备份和出错回滚。
- 发布脚本增加 2.2.0 的公网 WSS 握手和身份认证检查。App 内同步完成后完整下载并比对 APK 大小及 SHA-256。
- 2026-12-28（UTC+8）以 `aaca648` 打标签 `v2.2.0`，GitHub Latest 与 App 内双渠道发布，APK SHA-256 `babf8ee4499fa6a4a16562895c65a731a34fbbc81749f5eb0a107e1ad11b69fc`。中继 Upgrade 补丁已应用，Web 一起听已开启。
- 具体进展见 [当前状态](TOGETHER_PROGRESS.md)。

## 初始候选版本

基于 `35c7c4b`。分支 `feature/together`。

|本地提交|内容|
|---|---|
|`b1121bf`|保存 M1-01 已有的 WSS 后端接入、连接管理、JWT、封禁与代理检查。|
|`f295ca1`|私密房间、设备和成员管理、邀请、转让、断线保留与自动回收。|
|`e46dd12`|权威时间线、队列、模式、角色权限、投票和内存聊天。|
|`35f0f76`|时间采样与重连、统一监听入口、Nginx Upgrade 配置模板。|
|`7be7dec`|Web 一起听面板、播放器隔离与恢复、调试信息、Chrome 测试。|
|`4b3d334`|主 Android 工程的 Media3 播放服务、OkHttp 连接、时钟校准及原生房间界面。|
|`bf45633`|跨端测试工具，连接真实 Web 与两个 JVM 运行的 Android 协议客户端。|
|`a98abfe`|并发房间、频繁加入退出与加速时间线测试。|
|`49ef09f`|停用开关、身份恢复、精确曲长、指令确认与排序、双栈 WSS 和转码回归。|

## 运维影响

新增 Python 依赖 `websockets>=15,<17`。生产安装请使用[部署步骤](TOGETHER_DEPLOYMENT.md)。后端、静态 Web 文件及 Nginx 模板需作为配套版本评审。没有新增 SQL Server 表或列。没有引入 Redis、WebRTC 或新的生产 Node 服务，Node 仅供自动化测试。正式发布前按[验收报告](TOGETHER_TEST_REPORT.md)完成待测项目。
