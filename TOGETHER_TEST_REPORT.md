# Together V1.0 本地验收报告

## 2.2.5 Beta 第三轮独立验收问题修复与全量回归（2026-12-29 UTC+8，未发布）

针对第三轮独立验收报告（`logs/third29/第三轮验收报告.md`）暴露的 P0 问题（队列播空或清空进入 `WAITING` 后，成员点击「暂时离开 / 重新同步」因 `playback_id` 校验与序列化口径不统一而失效，导致重返成员错过新歌前奏），统一了服务端、Web 与 Android 在 `WAITING` 周期的非空 `playback_id` 定义与校验规则，并补充覆盖场景 A–J 的正式回归测试；一至三轮全部独立补测按原样执行零修改通过：

|测试套件|执行命令|通过 / 总计|失败 / 跳过|关键结果|
|---|---|---|---|---|
|第三轮独立等待期状态切换|`python -B logs/third29/waiting.py`|4 / 4|0 / 0|持续收听（2 人 / 4000 ms）、持续暂离（1 人 / 500 ms）、暂离→重同步（2 人 / 4000 ms）、收听→暂离（1 人 / 500 ms）全部通过（此前 2/4）|
|第三轮双 Chrome 对照组（1500 ms 延迟）|`QA_CONTINUOUS=1 python -B logs/third29/chrome_waiting.py`|全部通过|0 / 0|房主 `1887 ms (0.006 s)` vs 成员 `1893 ms (0.0 s)`，事件差 `6 ms`（此前 1 ms）|
|第三轮双 Chrome 恢复收听组（1500 ms 延迟）|`python -B logs/third29/chrome_waiting.py`|连续 3 次全通|0 / 0|首次 `1900 ms (0.0 s)` vs `1905 ms (0.0 s)`（差 `5 ms`）；复测 `1901 ms (0.0 s)` vs `1896 ms (0.0 s)`（差 `5 ms`）；全量回归复跑 `1905 ms (0.0 s)` vs `1900 ms (0.0 s)`（差 `5 ms`）（此前差 1510 / 1239 ms、从 1.51 / 1.23 s 起播）|
|第一、二轮独立补测|`rooms_probe.py`、`web_probe.mjs`、`resume_probe.py`、`AcceptanceProbeTest` (4/4)、`FollowupProbeTest` (5/5)|全部通过|0 / 0|无回归，全部独立脚本逐字节未改|
|后端正式单测|`python -B -m unittest discover -s backend -p "test_*.py" -v`|50 / 50|0 / 0|新增 `test_waiting_state_participation_matrix_and_epoch_isolation`（A–G、I）与 `test_mixed_web_and_android_waiting_participation_over_ws`（J）|
|Web 同步与 `RoomPlayer` 单测|`node tools/test-together-sync.mjs`|全部通过|0 / 0|新增 `WAITING` 参与状态切换、断线重连恢复 `standby` 与禁止 `ready` 回归|
|双 Chrome 浏览器正式集成|`python -B tools/test_together_web.py`|全部通过|0 / 0|常规双端时间线差 `3 ms`，智能切歌 `[512 ms, 513 ms]` 均于 `0.0 s` 起播；新增 `CLEAR → WAITING → 暂离/重同步 → 1200 ms 延迟点歌` 正式回归通过|
|Chrome + 双 Android 联调（含正式全量 Android 单测）|`python -B tools/test_together_web.py --android`|62 / 62|0 / 0|新增 `round3Regression_waitingParticipationCallsHeadsetReconnectAndWireCommand`（`TogetherAudioInterruptionTest` 18/18），覆盖 `TogetherWire.command`、空房、等待期断线重连及电话/耳机插拔，零跳过|
|本地负载与未缩放 1.0x 弱网矩阵|`test_together_load.py` / `test_together_weaknet.py`|全部通过|0 / 0|17 连接中位 `6.80 ms` / 最大 `33.09 ms`；128 kbps 真实首段 30,000 B 下载 `1907 ms`（SHA-256 校验通过）；`SimSyncPlayer` 模拟时间线结果（非真机出声）`sim_start_delay=2484 ms`、`start spread=0.0 ms`|
|Android 构建与 Lint|`gradle --offline -p android :app:assembleDebug :app:assembleRelease :app:lintDebug`|全部成功|0 / 0|`versionName=2.2.5`、`versionCode=41`；Lint `0` 错误、`9` 警告；Debug APK `11,223,092` 字节（SHA-256 `8627FA237FE819FE42064A06ED1BE2320B01A8767E7AB09EDE3DC3EA330E430B`）|

- **测试边界与真机限制**：上述双 Chrome 观测的是浏览器 `HTMLAudioElement` 的 `playing` 事件时间与媒体 `currentTime`，弱网测试中 `SimSyncPlayer` 指标为模拟播放器时间线结果；当前未连接物理 Android 真机，真实手机运营商通话、微信/会议语音、真实有线/USB-C/蓝牙 A2DP/LE Audio 耳机路由、OEM 锁屏保活、中文输入法与双机物理扬声器起播声对齐仍待真机验收。

## 2.2.5 Beta 第二轮独立复验问题修复与全量回归（2026-12-29 UTC+8，未发布）

针对第二轮独立复验报告（`logs/recheck29/复验报告.md`）暴露的 5 项交叉场景缺陷（暂停/等歌/预缓冲/通话期间拔耳机防外放、恢复收听后重新参与统一预缓冲、快速确认绕过 450 ms 切歌防抖、音频 Duck 状态被 500 ms 周期同步提前撤销、重复预加载将零字节取消/失败任务误标完成）完成定向修复，且在**完全不修改独立验收脚本**的前提下全部通过并纳入项目正式回归套件：

|测试套件|执行命令|通过 / 总计|失败 / 跳过|关键结果|
|---|---|---|---|---|
|第二轮独立 Android 补测|`gradle -I ../logs/recheck29/qa.gradle --offline :app:testDebugUnitTest --rerun --tests "*FollowupProbeTest"`|5 / 5|0 / 0|`unplugDuringRoomPauseThenHostResumes`、`unplugDuringPlaybackControl`、`fastAckDoesNotDefeatDebounce`、`duckUntilFocusGain`、`duplicatePreloadDuringReadIsNotCompletion` 全通（此前 1/5）|
|第二轮独立 Web + 后端恢复补测|`python -B logs/recheck29/resume_probe.py`|全部通过|0 / 0|MediaSession 恢复发出 `READY(active)`，下一首 `participants=2`、`delay_ms=4000`、`standby=set()`（此前 `participants=1 / 500 ms / {'2'}`）|
|第一轮独立 Android 补测|`gradle -I ../logs/check29-probes/qa.gradle --offline :app:testDebugUnitTest --rerun --tests "*AcceptanceProbeTest"`|4 / 4|0 / 0|4 项保持全通，无回归|
|第一轮独立后端 / Web 补测|`python -B logs/check29-probes/rooms_probe.py` / `node logs/check29-probes/web_probe.mjs`|全部通过|0 / 0|无效 CREATE 零残留、旧 `playback_id` 免疫、Web MediaSession 与 Range 守卫保持通过|
|后端正式单测|`python -B -m unittest discover -s backend -p "test_*.py" -v`|48 / 48|0 / 0|新增 `test_active_resume_clears_standby_without_premature_ready`|
|Web 同步与 `RoomPlayer` 单测|`node tools/test-together-sync.mjs`|全部通过|0 / 0|新增开播后恢复 `active`、未缓冲恢复不误报 `ready`、0 字节 HTTP 206 不标 `warmed` 回归|
|本地负载与 2h 模拟|`python -B tools/test_together_load.py`|全部通过|0 / 0|17 连接（广播中位 6.99 ms / 最大 44.47 ms）、2200 次进出、200 首队列耗尽与恢复、2h 零漂移|
|未缩放 1.0x 真实限速弱网矩阵|`python -B -u tools/test_together_weaknet.py`|全部通过|0 / 0|真实 128 kbps 首段 30,000 B 下载 `1926 ms`（SHA-256 通过），详见下表边界说明|
|双 Chrome 浏览器集成|`python -B tools/test_together_web.py`|全部通过|0 / 0|双端时间线差 `47 ms`，智能开播 `[512 ms, 512 ms]` 均于 `0.0 s` 起播|
|Chrome + 双 Android 联调（含正式全量 Android 单测）|`python -B tools/test_together_web.py --android`|61 / 61|0 / 0|新增 5 项第二轮正式 Android 回归用例（`TogetherAudioInterruptionTest` 增至 17/17），零跳过|
|Android 构建与 Lint|`gradle --offline -p android :app:assembleDebug :app:assembleRelease :app:lintDebug`|全部成功|0 / 0|`versionName=2.2.5`、`versionCode=41`；Debug APK `11,222,795` 字节（SHA-256 `2599257C1F7997B9E235E26F189DA07B4194532443FC92C354F80747ABCC0B18`）|

### 弱网实测与模拟边界说明（`tools/test_together_weaknet.py`）

- **真实网络/传输指标（未经时间缩放，1.0x 真实速率）**：
  - 有序 TCP 代理时钟估算（每档 8 样本）：30 ms 档时钟 P95 `5.4 ms` / 开播 `531 ms`；150 ms 档 P95 `7.8 ms` / `906 ms`；300 ms 档 P95 `15.4 ms` / `1063 ms`；600 ms 档 P95 `14.9 ms` / `1594 ms`；50–500 ms 抖动 + HoL 档 P95 `130.9 ms` / `1203 ms`。
  - 真实 HTTP 限速首段传输（30,000 B 确定性测试载荷）：FastA（1000 kbps / 30 ms RTT）下载耗时 `377 ms`、WeakB（128 kbps / 150 ms RTT）下载耗时 `1926 ms`，首段 SHA-256 逐字节校验通过；延迟 ACK 重复执行 `0`、重复聊天 `0`、3 秒断网恢复 `9.0 ms`、15 秒保留期恢复通过、>35 秒返回 `MEMBERSHIP_EXPIRED`、10 人混合房 4 秒上限放行通过。
- **模拟播放器指标（`SimSyncPlayer`，非真机出声）**：
  - 上述测试中 `sim_start_delay=2485 ms`、`sim_player_err`（均值 `3.7/3.9 ms`，P95 `7.4/7.9 ms`）、`SimSyncPlayer start spread=0.0 ms` 与双端模拟时间线差 `0.5 ms` 均由纯软件 `SimSyncPlayer` 推进得出，仅验证时钟与调度算法逻辑，**不代表物理手机扬声器、蓝牙音频链路或真实编解码器的实际出声对齐误差**。
- **尚未验证的真机场景**：当前未连接物理 Android 真机，运营商电话呼入/接听、微信/会议语音通话、真实 3.5 mm / USB-C / 蓝牙 A2DP / LE Audio 插拔与佩戴检测、各手机厂商音频焦点/Duck 授予策略、真实扬声器防外放与双机起始声实听、中文输入法与锁屏后台保活仍需真机验收。

## 2.2.5 Beta 独立验收问题修复与复验（2026-12-29 UTC+8，未发布）

针对独立验收报告（`logs/check29-probes/验收报告.md`）暴露的 11 项状态管理、异常恢复、预加载与音质问题完成修复，全部独立补测按原样执行并通过，同时将全部补测场景纳入项目正式回归测试并升级弱网脚本为未缩放 1.0x 真实限速：

|测试套件|执行命令|通过 / 总计|失败 / 跳过|关键结果|
|---|---|---|---|---|
|独立后端补测|`python -B logs/check29-probes/rooms_probe.py`|全部通过|0 / 0|无效 CREATE 后索引计数 `0 0 0` 且重试成功；旧 `READY/standby` 后参与者仍为 `2`、等待 `4000 ms`、`standby=set()`|
|独立 Web 补测|`node logs/check29-probes/web_probe.mjs`|全部通过|0 / 0|房间暂停与开播前 3 秒 `play` 调用均为 `0`；未知网络 `wifi_only=false`；忽略 Range 的 HTTP 200 消耗 `0` 字节且 `warmed=false`|
|独立 Android 补测|`gradle -I ../logs/check29-probes/qa.gradle --offline :app:testDebugUnitTest --tests "*AcceptanceProbeTest"`|4 / 4|0 / 0|`noUnblockOnCloseDuringCall`、`joiningWhileHeadsetDisconnected`、`lowerQualityShouldLowerDemand`、`cancelStopsRunningPreload` 全部通过（此前 0/4）|
|后端正式单测|`python -B -m unittest discover -s backend -p "test_*.py" -v`|47 / 47|0 / 0|纳入 CREATE 回滚与乱序/旧 `playback_id` 准备消息免疫回归|
|Web 同步与 `RoomPlayer` 单测|`node tools/test-together-sync.mjs`|全部通过|0 / 0|纳入 MediaSession 隔离、严格 `wifi_only`、HTTP 200 Range 拒绝、纯只读 `peekNextQuality` 与 `playSong` 自适应音质直通验证|
|本地负载与 2h 模拟|`python -B tools/test_together_load.py`|全部通过|0 / 0|17 真实连接（广播中位 8.06 ms / 最大 50.85 ms）、2200 次进出、200 首队列耗尽与恢复、2h 零漂移|
|未缩放 1.0x 真实限速弱网矩阵|`python -B -u tools/test_together_weaknet.py`|全部通过|0 / 0|详见下表（分别输出时钟误差、播放器进度误差、实际开播延迟与首段 SHA-256 完整性）|
|双 Chrome 浏览器集成|`python -B tools/test_together_web.py`|全部通过|0 / 0|时间线差 `19 ms`，智能开播 `[503 ms, 510 ms]` 均于 `0.0 s` 起播|
|Chrome + 双 Android 联调（含正式全量 Android 单测）|`python -B tools/test_together_web.py --android`|56 / 56|0 / 0|纳入跨进退房音频中断竞态、预加载中止、`wifi_only` 与音质降级回归，零跳过|
|Android 构建与 Lint|`gradle --offline -p android :app:assembleDebug :app:assembleRelease :app:lintDebug`|全部成功|0 / 0|`versionName=2.2.5`、`versionCode=41`；Debug APK 11,220,567 字节（SHA-256 `91D83D18736205885057F70C00EBFFAE9049A5652525A6A0F023E2712C87D8E6`）|

### 未缩放 1.0x 真实限速与弱网矩阵实测（`tools/test_together_weaknet.py`）

1. **服务器时钟估算误差与开播等待（有序 TCP 代理，每档 8 样本）**：

|网络场景|实测 RTT P50|时钟误差均值|P50|P95|最大误差|智能开播等待|
|---|---:|---:|---:|---:|---:|---:|
|正常网络（RTT 30 ms）|31.0 ms|3.8 ms|3.7 ms|7.5 ms|7.5 ms|532 ms|
|一般网络（RTT 150 ms）|148.5 ms|4.5 ms|3.8 ms|12.7 ms|12.7 ms|907 ms|
|普通弱网（RTT 300 ms）|297.0 ms|7.5 ms|5.5 ms|14.7 ms|14.7 ms|1078 ms|
|高延迟网络（RTT 600 ms）|593.5 ms|10.0 ms|11.8 ms|14.3 ms|14.3 ms|1641 ms|
|网络抖动 + HoL（50–500 ms）|359.0 ms|65.9 ms|69.6 ms|123.1 ms|123.1 ms|1203 ms|

2. **未经时间缩放（1.0x 真实墙钟速率）双端限速对听（FastA 1000 kbps / 30 ms RTT vs WeakB 128 kbps / 150 ms RTT，30,000 B 首段 2.0 s 音频）**：

|客户端|首段真实下载耗时|服务器时钟 P95|播放器进度误差（均值 / P95 / 最大）|实际开播延迟|起播偏移|首段音频 SHA-256 完整性|自动 seek|
|---|---:|---:|---|---:|---:|---|---:|
|FastA (1000 kbps)|360 ms|8.0 ms|3.9 ms / 9.4 ms / 9.4 ms|2453 ms|9.5 ms|通过（30,000 B）|0|
|WeakB (128 kbps 真实未缩放)|1918 ms|2.6 ms|3.6 ms / 8.9 ms / 8.9 ms|2453 ms|9.0 ms|通过（30,000 B）|0|

- 双端起播离散度 `0.0 ms`，双端播放时间线差均值 `0.5 ms` / P95 `0.5 ms`；延迟 ACK 重复执行 `0`、重复聊天 `0`、3 秒断网切端口恢复 `5.2 ms`、15 秒保留期恢复通过、>35 秒返回 `MEMBERSHIP_EXPIRED`、10 人混合房 4 秒上限放行通过。
- **剩余限制（真机待验收）**：真实手机运营商来电/微信语音通话、真实 3.5 mm/USB-C/蓝牙 A2DP/LE Audio 插拔与佩戴检测、不同 Android OEM 锁屏/后台保活与中文输入法候选栏、公网 2 小时真实弱网实听与带明确起始声测试音的双机实测仍需在物理真机复验。

## 2.2.5 Beta P0 + P1 深度优化验证（2026-12-28 UTC+8，未发布）

本次围绕 P0-01 至 P0-10（智能预缓冲、弱网恢复校准、操作防抖幂等、无感重连、等待点歌、聊天可靠发送与重试、电话/音频焦点、耳机路由防外放、系统媒体控制隔离、统一播放阻止状态机）与 P1-01 至 P1-07（下一首音频真实预加载、弱网音质适应、局部刷新性能、聊天草稿、重复点歌提醒、排队预计时间、网络与成员准备状态）执行了全链路自动化与弱网代理测试：

|测试套件|执行命令|通过 / 总计|失败 / 跳过|环境说明|
|---|---|---|---|---|
|后端单元与 WS 集成|`python -B -m unittest discover -s backend -p "test_*.py" -v`|45 / 45|0 / 0|本机 Python 3.12 隔离回环，未连 SQL Server|
|Web 同步与算法单测|`node tools/test-together-sync.mjs`|全部通过|0 / 0|Node 24.22 虚拟时间线（0.75x–2.0x 两小时漂移、P0-02/P1-05/P1-06/P1-07）|
|负载与长时模拟|`python -B tools/test_together_load.py`|全部通过|0 / 0|2/5/10 人三房 17 连接（广播中位 6.88 ms / 最大 43.47 ms）、2200 次进出、2 小时零漂移、200 首队列耗尽与恢复|
|弱网与故障注入矩阵|`python -B tools/test_together_weaknet.py`|全部通过|0 / 0|本机有序 TCP 延迟/抖动/HoL 代理 + 限速 HTTP Range 服务端|
|双 Chrome 浏览器集成|`python -B tools/test_together_web.py`|全部通过|0 / 0|真实无头 Chrome（1320 px + 390 px），双端时间差 37 ms，智能开播 [580 ms, 581 ms] 均于 0.0 s 起播，含重复点歌提醒、草稿保留与等待点歌|
|Chrome + 双 Android 联调|`python -B tools/test_together_web.py --android`|53 / 53|0 / 0|Chrome + Robolectric/OkHttp 双客户端，`TogetherTest.webAndTwoJavaClients` 与全量 Android 单测零跳过通过|
|Android 构建与 Lint|`gradle --offline :app:assembleDebug :app:assembleRelease :app:lintDebug`|全部成功|0 / 0|JDK 17 + Gradle 8.13 离线，`versionName=2.2.5`、`versionCode=41`；Debug APK 11,215,253 字节（SHA-256 `CAFCAC88FE50B7357ADB09BCBEDE72CD8481D14C8C726919FA1D3E8279A86FAD`）|

### 弱网有序 TCP 代理实测数据（`tools/test_together_weaknet.py`）

|网络场景|样本数|实测 RTT P50|时钟误差均值|P50|P95|最大误差|智能开播耗时|
|---|---:|---:|---:|---:|---:|---:|---:|
|正常网络（RTT 30 ms）|8|31.0 ms|6.1 ms|7.5 ms|12.9 ms|12.9 ms|531 ms|
|一般网络（RTT 150 ms）|8|141.0 ms|10.6 ms|11.5 ms|17.4 ms|17.4 ms|891 ms|
|普通弱网（RTT 300 ms）|8|296.5 ms|5.0 ms|4.1 ms|10.5 ms|10.5 ms|1063 ms|
|高延迟网络（RTT 600 ms）|8|594.0 ms|5.5 ms|5.7 ms|8.9 ms|8.9 ms|1625 ms|
|网络抖动 + HoL（50–500 ms）|8|359.5 ms|63.3 ms|69.8 ms|118.5 ms|118.5 ms|1203 ms|

- **延迟 ACK 与并发幂等**：重复 `NEXT` 与重复 `CHAT(client_id)` 在高延迟链路下实测 `dup_exec = 0`、`dup_chat = 0`。
- **断线恢复**：3 秒断网 + 切端口重连恢复耗时 `12.4 ms`（`playback_id` 不变）；15 秒断线保留期内恢复成功；>35 秒断线准确返回 `MEMBERSHIP_EXPIRED`；10 人新旧混合房含慢速成员在 `4000 ms` 上限准时开播（零无限等待）。
- **限速 Range 预加载**：128 kbps / 320 kbps / 1000 kbps 均返回 `206 Partial Content` 与 `Cache-Control: private, max-age=300`。
- **Android 专项覆盖**：`TogetherAudioInterruptionTest` 覆盖 P0-10.4 全部 35 项多事件竞态场景、Media3 `SimpleCache` 前缀字节零重复回源复用与跨账号隔离、`AdaptiveQualityController` 防震荡降级恢复、200 首队列 + 10 成员 15 次连续聊天/投票刷新期间 `settingsBuildCount` 恒定不变；`PlaybackSpacingTest` 验证所有新增播放页顶部状态及等待点歌界面在 `320/360/390/418 dp` 及 `720×360` 横屏下主布局零偏移。
- **尚未完成的真机验证（严禁以模拟测试替代）**：真实手机运营商来电/微信语音通话、真实 3.5 mm/USB-C/蓝牙 A2DP/LE Audio 耳机插拔与佩戴检测、不同 Android OEM（小米/华为/OPPO/vivo/三星）锁屏与后台保活策略、公网长时 2 小时弱网实听与覆盖升级。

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
