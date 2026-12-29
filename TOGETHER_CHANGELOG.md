# Together V1.0 候选版本变更记录

## MusicCloud 2.2.5 Beta（工作区未发布：第一至三轮独立验收问题修复 + P0/P1 深度优化）

- 针对第三轮独立验收报告（`logs/third29/第三轮验收报告.md`）修复 `WAITING` 等待点歌期间成员参与状态更新失效问题：
  - 统一 `WAITING` 周期的 `playback_id` 定义：`Playback.__init__` 与 `start(None)` 均为每个等待周期分配唯一非空 24 位十六进制 `playback_id`；服务端 `report_ready` 与 `rooms.py` 统一按当前非空 `self.id` 严格校验，且在无当前曲目时仅允许 `standby`/`active`、拒绝 `ready`/`failed`，同时隔离旧曲目与旧等待周期的迟到消息。
  - 修复 Android `TogetherWire.command` 无条件覆盖显式传入 `playback_id` 的缺陷（改为仅在缺省时从快照补齐），统一 Android `TogetherPlayer` 与 Web `RoomPlayer` 在 `WAITING` 状态使用快照 `playback_id` 上报 `standby`/`active`；补充 `WAITING` 期间断线重连重新上报 `standby` 及 Android 等待期接听/挂断电话、耳机断开/重连处理。
  - 第三轮独立补测 `waiting.py` 4/4、双 Chrome 对照组与恢复收听组（1500 ms 延迟下双方 0.0 s 起播，差 5 ms）全部通过，第一、二轮独立补测保持全通，正式测试增至后端 50/50、Android 62/62（零跳过）。
- 针对第二轮独立复验报告（`logs/recheck29/复验报告.md`）修复全部 5 项交叉场景问题：
  - **暂停/等歌/预缓冲/通话期间拔耳机防外放**：`LocalPlaybackGate.onOutputDeviceLost` 在启用防外放且会话未结束时一律写入 `OUTPUT_DEVICE_LOST`，并与自动恢复资格 `wasListeningBeforeOutputLoss` 独立记录，避免房主恢复、切歌或重连触发意外外放，同时尊重用户的 `audio_pause_noisy` 与 `audio_resume_reconnect` 偏好。
  - **恢复收听后重新参与统一预缓冲**：后端 `READY` 新增向后兼容状态 `active`（继续严格校验 `playback_id`），将“设备参与收听（`standby`/`active`）”与“当前曲目缓冲就绪（`ready`/`failed`）”解耦；Android（本地恢复、通话结束、耳机重连、暂时离开恢复、重连同步）与 Web（MediaSession 播放、解除待机、暂时离开恢复、重连）在歌曲已开播后恢复收听时主动上报 `active`，未缓冲完恢复期间不误报 `ready`。
  - **快速确认不绕过切歌防抖**：Android `TogetherPlayer` 与 Web `together.js` 分离单曲在途锁（收到新 `playback_id` 解除）与跨歌曲 450 ms 用户点击防抖窗口（覆盖上一首、下一首与系统媒体按键，不拦截自然切歌 `ENDED`）。
  - **音频 Duck 状态保持至 `AUDIOFOCUS_GAIN`**：`AudioInterruptionController` 引入 `FocusState`（`NONE/GRANTED/DUCKED/WAITING_DELAYED/LOST_TRANSIENT`），已持有焦点或处于 `DUCKED` 时不重复向系统请求焦点、不重置压低音量，切歌短时预缓冲等待也保留现有 Duck，直至收到 `AUDIOFOCUS_GAIN` 平滑恢复用户原音量。
  - **重复预加载零字节不误标完成**：`PlaybackPreloadCache` 将在途去重（`activeKey`）与完成标记（`completedKey`）彻底分离，要求实际缓存字节 `> 0` 方可判定 `isPreloaded`，取消或异常中断后允许同曲重新预加载；Web 预加载同样要求 `totalBytes > 0` 才标记 `audioWarmed`。
  - 第二轮全部独立补测通过（`FollowupProbeTest` 5/5、`resume_probe.py` 通过），第一轮独立补测保持全通（`AcceptanceProbeTest` 4/4、`rooms_probe.py`、`web_probe.mjs`），正式测试增至后端 48/48、Android 61/61（零跳过）。
- 针对独立验收报告（`logs/check29-probes/验收报告.md`）修复全部 11 项问题：
  - 分离 `LocalPlaybackGate` 物理设备阻止位（`OUTPUT_DEVICE_LOST`、`AUDIO_FOCUS_TRANSIENT`、`AUDIO_FOCUS_PERMANENT`）与房间生命周期阻止位，进房、退房、房间关闭、重连与切号均保留有效设备保护与通话中手动暂停状态。
  - 后端 `report_ready` 先校验 `playback_id` 再更新 `standby_devices`/`ready_capable_devices`，杜绝旧歌延迟消息缩短新歌等待时间；`CREATE` 先完成队列配置校验再原子写入 `hub.users`/`hub.devices`/`hub.rooms`，失败零残留。
  - Web MediaSession `play` 与 `unlock()` 统一经由 `canEmitAudioNow()` 守卫，房间暂停或开播倒计时内不再提前调用 `audio.play()`。
  - Android `PlaybackPreloadCache` 新增 `CacheWriter.cancel()` 与可取消上游 `CancellableDataSource` 真正中止在途下载；Web 预加载拒绝忽略 `Range` 的 HTTP 200 整包响应并限制读取字节上限；Android 与 Web 的「仅 Wi-Fi」模式在网络类型未知时默认禁止预加载，且切回蜂窝时即时中止。
  - 修复 Android 与 Web `original` 误降级为 `hires` 的缺陷，严格按真实可用音质与估算码率单级降档；拆分纯只读 `peekQualityForNextTrack`/`peekNextQuality` 避免预加载改写当前曲目手动锁与缓冲统计；Web `playSong` 接入 `options.quality` 直通自适应选档结果。
  - 将全部独立补测纳入正式回归套件（后端 47/47、Android 56/56、Web 同步与双 Chrome 全通），升级弱网脚本为 1.0x 未缩放真实限速并分项输出时钟误差、播放器进度误差、开播延迟与首段 SHA-256 完整性。
- 保持当前分支版本 `2.2.5`（`versionCode 41`，保留 `Beta` 标识），未新增任何 Android 敏感权限或生产第三方依赖，完整保留原有 22 项既有功能与向后兼容 V1 协议。
- **P0-01 智能预缓冲与统一预约开播**：服务端新增向后兼容的 `supports_ready` 能力协商、`READY(ready|standby|failed)` 握手、`playback_phase` 与 `prepare` 快照；全员就绪最快 `500 ms` 齐声开播，慢端最晚 `4000 ms` 放行，兼容纯旧端（`1500 ms`）与新旧混合房间。
- **P0-02 弱网缓冲恢复与动态校准**：Android `TogetherClock.SyncCalibrator` 与 Web `SyncController` 新增缓冲恢复保护期（750–1500 ms）、死区迟滞（100/65 ms）、800–1500 ms 缓冲感知决策、seek 冷却与去重及时钟抖动阻尼。
- **P0-03 操作防重复与命令可靠性**：下一首/上一首防抖与按 `playback_id` 锁定、快速播放/暂停意图合并、拖动进度条防回弹、点歌/取消去重与幂等收敛。
- **P0-04 短暂断网与无感重连**：0–2 秒静默重连保留已缓冲音频、2–10 秒展示正在重连、保留期内收敛退避上限、网络切换首帧即时重连 + 突发防抖、`playback_id` 未变不重载整首音频。
- **P0-05 队列耗尽等待点歌**：Android 队列播完保持播放页与聊天预览不退出，展示「大家点的歌已播完 · 等待下一次点歌」及「＋ 去点歌」入口，禁用无效控制。
- **P0-06 聊天可靠发送与重试**：新增 `client_id` 服务端幂等去重、`REJECT.request_id` 回显及本地 `SENDING/RETRYING/SENT/FAILED` 状态，失败保留原文支持重试、编辑、复制与删除。
- **P0-07 至 P0-10 音频中断、耳机路由与系统媒体控制**：新增单焦点所有者 `AudioInterruptionController` 与纯 Java 状态机 `LocalPlaybackGate`，独立维护各项播放阻止原因与会话 epoch，通话/焦点丢失/拔出耳机仅暂停本机并上报 `standby`，防止通话结束意外扬声器外放；默认锁屏/耳机控制仅作用于本机，并在设置页提供完整开关。
- **P1-01 至 P1-07 体验与性能增强**：Android Media3 `SimpleCache` 下一首音频前缀真实缓存复用（按账号隔离）与 Web 有界 HTTP Range 预加载；弱网单级音质自适应（`· 智能调整`）与下一首恢复；`TogetherDialog` 分区脏键刷新 + `DiffUtil`；按 `(uid, room_id)` 内存保存聊天草稿与光标；重复点歌提醒；排队位置「你点的」与可靠预计时间；窗口化网络健康指示点、连接详情弹窗与成员准备状态。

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
