# Together V1.0 本地验收报告

## 2.2.3 Beta 全应用进度条与控件主题色一致性验证（2026-12-28 UTC+8）

- **Android 单测 `40` 项全部通过（`0` 失败、`0` 错误）**：升级主题色断言，验证在自定义主题（如 `#3c6cb4` 蓝色）下，所有 `LinearProgressIndicator`、`CircularProgressIndicator`、`SeekBar` 的主色与同色系透明底轨色、通知栏 `ThemeColors.current()` 主题色、`MaterialRadioButton` 勾选色及 `EditText` 选中高亮色均严格匹配当前主题，零默认绿色泄漏。
- **构建与签名**：`versionName=2.2.3`、`versionCode=38`，`:app:assembleRelease` 与正式签名校验通过。

## 2.2.2 Beta 弹窗防截断与高度优化验证（2026-12-28 UTC+8）

- **Android 单测增至 `40` 项通过（`0` 失败、`0` 错误）**：新增 `longThreeButtonDialogNeverClipsStackedButtons`，在 `320dp × 580dp` 紧凑视口下验证 40 行更新说明 + 三个纵向堆叠按钮（忽略此版本 / 跳过 / 立即更新）完整保留在 `buttonPanel` 与 `parentPanel` 内不被截断，正文滚动区位于按钮区上方。
- **构建与签名**：`versionName=2.2.2`、`versionCode=37`，`:app:assembleRelease` 与正式签名校验通过。

## 2.2.1 Beta 界面重设计与主题色修复验证（2026-12-28 UTC+8）

- **Android 与跨端全量测试 `39/39` 通过（`0` 失败、`0` 错误、`0` 跳过）**：新增 `playlistAndTelegramChatKeepPinnedFooterAndJumpToLatest`（验证 40 首长队列独立 `RecyclerView`、顶底栏固定、Telegram 风格三种消息气泡、状态刷新不丢输入草稿、上滑浮现「↓ 最新消息」与新消息计数及点击回底）与 `progressBarsAndSeekBarMatchSelectedThemeColor`（验证切换至蓝色 `#3c6cb4` 等主题后，播放页 `SeekBar` 的进度/滑块/底轨/缓冲轨及 `LinearProgressIndicator`、`CircularProgressIndicator` 均跟随 `ThemeColors`、不再残留默认绿色）。
- **构建与签名**：`versionName=2.2.1`、`versionCode=36`，`:app:assembleDebug` 与 `:app:assembleRelease` 均通过，与线上 `2.2.0`/`2.1.11` 使用同一正式签名证书，DEX 内置主机为 `music.yuzusoft.cn`。

## 2.2.0 Beta 上线验证（2026-12-28 UTC+8）

|环节|结果|环境|
|---|---|---|
|后端隔离单测|34/34 通过|隔离 worktree，独立 Python 3.12 venv，未连接生产库|
|负载与长时模拟|2/5/10 人三房 17 连接，回环广播中位 5.60 ms、最大 36.43 ms；2200 次加入退出；两小时加速时间线无累计漂移|本机回环（模拟）|
|客户端同步模拟|600 ppm 漂移两小时，峰值 100.3 ms，重定位 1 次|Node 虚拟时间线（模拟）|
|双 Chrome|桌面 1320 px 与窄屏 390 px 布局、播放、中途加入、聊天转义、下一首、暂停、暂停拖动、刷新恢复、离开与恢复 PASS；单次时间线差 112 ms|Playwright + 临时站点，FFmpeg 7.1|
|跨端|Chrome + 两个 Java 协议客户端：NEXT、SEEK、重连、聊天、RESUME PASS|Robolectric + OkHttp|
|Android 单测与构建|37 tests，0 failures，0 errors，0 skipped；`:app:assembleDebug` 与 `:app:assembleRelease` 均成功|JDK 17，Gradle 8.13 离线|
|候选包|`--prepare-only` 通过；签名与线上 2.1.11 同一证书；dex 主机为 music.yuzusoft.cn；重建清单与归档一致|本地|
|公网 WSS|功能开启后 HTTP 101，未认证 PING 收到 ERROR/AUTH_REQUIRED|公网|
|公网受控账号与线上 Web UI|同一测试账号两条连接（浏览器 Origin / 原生无 Origin）AUTH_SUCCESS 约 62 ms，连接 ID 不同；建房、24 h 邀请、加入、点歌、播放、暂停、暂停拖动、下一首、聊天、单设备离开、解散，两端 seq 一致；个人播放 Range 206；真实 Chrome 登录线上站点验证底部入口、2.2.0 Beta 标识、1320/390 px 无横向溢出、玩法与规则打开返回、空房创建、暂时离开/重新同步与解散零报错|公网协议 + 真实 Chrome|
|双渠道下载|GitHub 附件与 App 内 `/api/android/updates/{sha256}/{filename}` 完整下载，大小与 SHA-256 与本地签名包三方一致|公网|

未验证（不得记为通过）：两个不同账号的公网互通、Web/Android 公网实机播放、手机从 2.1.11 覆盖升级、锁屏/蓝牙/来电/切网、连续 2 小时真实网络误差及资源指标。

## 2.2.0 Beta 增量验证

- 项目运行时依赖的后端隔离测试 34/34 通过。Android Debug 和 Release 均构建成功，Release 已校验签名。Android 在跨端环境通过 37/37，零跳过。新增 2.1.11 主题恢复、投票显示及规则入口测试。Robolectric 的 Activity 重建测试与滚动动画用例同进程时可复现两个失败，分测试类隔离 JVM 后全量通过，保留滚动中间状态及终点断言。
- 双 Chrome 通过引导、模式说明、窄屏宽度、搜索焦点、权限展示、切歌、断线恢复和个人播放回归。单次本机时间线采样差 110 ms。Chrome 与两个 Java 客户端联调通过。真实手机后台和音频输出待验收。
- 17 条连接，2、5、10 人三个房间。回环广播中位 5.70 ms，最大 35.36 ms。两小时加速模拟和 2200 次加入退出通过。
- SQL Server 执行 SELECT TOP (0)，仅检查 Users、Songs、AbuseBans 字段。公网就绪 200、受保护配置未登录 401、Web 模块 200。本机无代理凭据的 TLS 握手拒绝 403。公网 WebSocket Upgrade 仍返回 404，功能停用。未进行生产账号联调。
- 签名 APK 为 8,757,152 字节，SHA-256 为 `babf8ee4499fa6a4a16562895c65a731a34fbbc81749f5eb0a107e1ad11b69fc`。更新脚本采用本地模拟下载验证正确文件、同大小错误文件、截断和超长四种情况。尚未发布或完成公网下载比对。

## M7 原始报告

**以下为原始候选版本的隔离验证。** 本次在 Windows 上使用真实本机 TCP 连接、临时测试账号和静音音频。没有写入正式播放统计、用户记录或真实音乐目录。项目旧启动代码导入时会执行建表检查，后端测试在导入前替换数据库工厂、屏蔽 .env 和真实 ODBC 驱动，并在结束时断言驱动未被调用。日志中的迁移检查提示来自模拟对象。

## 最终结果

|测试|记录|覆盖范围|
|---|---|---|
|Python 3.12.13 全新环境|34 通过，0 跳过，10.579 秒|FastAPI 0.168.5、Uvicorn 0.58.0、websockets 16.1.1|
|项目依赖优先的隔离环境|34 通过，0 跳过，10.479 秒|FastAPI 0.139.0、Uvicorn 0.50.2，补充测试环境的 websockets 16.1.1|
|Android Debug|assembleDebug 成功|主 Java 工程，JDK 17、Gradle 8.13、SDK 35。未生成正式发布包。|
|Android 全量测试|34 通过，0 跳过，0 失败|在跨端环境执行 testDebugUnitTest。原有 30 项和 Together 的时钟、指令版本、服务生命周期、跨端协议四项。|
|双 Web|通过|独立 Chrome 上下文，1320 和 390 像素宽视口。创建、邀请、播放中加入、文本安全展示、切歌、暂停、紧接着定位、刷新恢复、解散、个人切歌。最终一次校正采样时刻后的时间线差 65 ms。|
|Web 与 Java，Java 与 Java|协议通过|Chrome 创建共享房间，两个 Robolectric 客户端运行 Android 的 TogetherWire 和真实 OkHttp WebSocket。两端收到相同播放实例，验证 NEXT、PAUSE、SEEK 到 18.4 秒、网络切换重新认证、成员去重、聊天、Web RESUME。未测手机扬声器输出。|
|IPv4 与 IPv6 WSS|通过|临时证书与独立信任上下文，在 127.0.0.1 和 ::1 进行 TLS、代理凭据、身份认证和心跳。没有接入公网隧道。|
|音频回归|通过|3.5 秒临时 WAV，曲长实测 3500 ms，使用项目 FFmpeg 生成标准 AAC 和高音质 MP3。三种音质分别请求完整文件和中间 256 字节，200、206 及逐字节比较通过。|
|配置模板|解析通过|Crossplane 在 http 上下文解析 HTTPS 模板，忽略依赖中继文件的 include。未代替目标机 nginx -t。|

Python 34 项由 5 项原有歌词翻译测试、9 项房间逻辑测试及 20 项连接与集成测试组成。两套 Python 环境测试内容相同。Android 独立运行若未提供临时联调服务，跨端用例会显式跳过。上表的全量结果来自开启联调服务后的重跑。

## 性能和资源

- 在一个 Uvicorn 测试进程同时创建 2、5、10 人三间房。17 条真实回环 WebSocket 连接并发点歌，校验各房间快照相同且房间之间隔离。每间房执行六次定位。第一轮 18 次从发送到全部成员收齐的中位耗时 5.81 ms、最大 35.53 ms。复跑中位 5.38 ms、最大 35.64 ms。服务端 SQL 和曲库使用测试替身。这是控制消息延迟，不是音频输出差。
- 2,200 次内存加入退出循环。第 200、1,200、2,200 次垃圾回收后，tracemalloc 记录 14,536、14,628、14,656 字节，剩余一个房主和一个连接。关闭实际三间房后用户、房间、设备、发送队列和连接登记均归零。这个样本不保证全天运行无泄漏。
- 服务端虚拟时钟每次推进 250 ms，共 28,800 步，以 181,023 ms 曲长循环，最终位置等于两小时对曲长取余。客户端另用 600 ppm 漂移模型和延迟异常值进行两小时虚拟时间测试，峰值约 100.3 ms，初始一次定位。均为加速模拟，未在真实设备上连续播放两小时。
- 浏览器测试采用临时静音 WAV、自动播放测试开关和回环 HTTP。采样反映 HTMLMediaElement 时间线。公网 200 ms 仍为优化目标，不能据此推断耳机输出、跨地区延迟或所有网络的误差分布。

## 已定位并修正的问题

1. 旧扫描记录将曲长截为整秒，可能丢失末尾。增加按文件版本缓存的精确时长读取。
2. 暂停后立即定位时后一个动作可能携带旧版本。服务端对发起者确认 request_id，Web 和 Android 按确认顺序执行本机播放操作，过期或断线时丢弃待执行意图。双 Web 重测包含该场景。
3. 跨端测试曾假定 NEXT 后仍然暂停。NEXT 会开始播放，测试改为等待明确的 PAUSE 快照再定位并验证 RESUME。
4. Chrome 切歌会取消旧的 Range 请求，Windows 测试服务器曾出现异步传输关闭提示。隔离 Web 工具使用 SelectorEventLoop，重跑通过。生产事件循环未改变。

## 重跑步骤

在仓库根目录使用 PowerShell。先按[部署文档](TOGETHER_DEPLOYMENT.md)创建独立 Python 3.12 环境。Web 工具需要本机 Chrome、Node 和可解析的 playwright 包。Node 仅为测试执行器。FFmpeg 放在项目已有位置或可执行文件搜索路径。没有 FFmpeg 时该用例只验证原始文件。

```powershell
$python = '.\.venv\Scripts\python.exe'
& $python -B -m unittest discover -s backend -p 'test_*.py' -v
& $python -B tools/test_together_load.py
node tools/test-together-sync.mjs
& $python -B tools/test_together_web.py
```

本机 Android 工具布局如下，其他机器按实际目录调整。首次构建需要预先准备 Gradle 缓存及 Robolectric SDK 35 镜像。跨端工具会在本机开启独立应用，自动分配回环端口、临时邀请码和令牌，结束后释放。测试不使用生产账号。

```powershell
$tools = Join-Path $env:LOCALAPPDATA 'MusicCloudAndroid'
$env:JAVA_HOME = Join-Path $tools 'jdk-17.0.21.1+2'
$env:ANDROID_HOME = Join-Path $tools 'sdk'
$env:TOGETHER_GRADLE = Join-Path $tools 'gradle-8.13\bin\gradle.bat'
& $env:TOGETHER_GRADLE --offline -p android :app:assembleDebug
& $python -B tools/test_together_web.py --android
```

## 待验收清单

- [ ] 使用独立 SQL Server 副本覆盖真实 ODBC、账号禁用、权限更新、曲库文件丢失、管理面板、数据库中断和恢复。确认无新的 DDL。
- [ ] 目标 Nginx 执行配置检查，校验证书、反向代理、SSH 长连接、真实客户端地址、IPv4 和可用时的 IPv6。中继未配置 IPv6 时不发布 AAAA。
- [ ] 两台实际手机及一台 Web 设备通过测试域名加入同一房间。实际播放常用格式、切换音质、切换扬声器和蓝牙、锁屏、耳机按键、通知栏、来电、断网、Wi-Fi 和蜂窝切换、后台省电、系统回收与重新进入。
- [ ] 未授权自动播放的浏览器、移动 Safari 和真实手机窄屏测试。执行弱网下的冷转码、快速切歌、反复接管房主和停用演练。
- [ ] 真实网络连续播放两小时。逐端记录时间线误差的中位、P95、峰值、缓冲时间与重连次数，区分稳定播放和缓冲恢复。观察 SQL 查询延迟、CPU、内存和上行带宽。
- [ ] 确认正式包版本号、签名、双渠道发布步骤和最终上线授权。当前没有发布或切换正式流量。
