# MusicCloud Together V1.0 架构

Together 使用一个 FastAPI 进程管理房间。控制流为 JSON over WSS。每端按自己的音质、音量和网络独立读取 `/api/stream/{song_id}`，音频不经房主转发。没有新增数据库对象、音乐副本或常驻的外部消息服务。

## 组件与边界

|职责|实现|
|---|---|
|入口与开关|`backend/main.py` 在静态站点之前注册路由和登录后的配置查询。`run_public.py` 的两个旧监听进程禁用 Together。|
|连接|`backend/together/service.py` 在握手前检查来源与 IP，首帧验证 JWT。单读、单写任务，连接断开后共同取消。每连接发送队列上限 24，慢端单独关闭。|
|权限|`PublicProxyHeaders` 校验代理，`fetch_active_ban`、`load_auth_user` 对 IP、用户、用户名检查 all 和 stream。查询在线程池执行，SQL Server 连接每次释放。|
|成员|`connections.py` 记录登录连接，`rooms.py` 按用户维护成员和设备集合。账号只能加入一个房间，设备需显式加入或恢复。|
|播放|`playback.py` 管理歌曲实例、队列、历史、票数、权限、时间线和选曲。`Hub.command` 在同一事件循环中同步应用变更，提交前的歌曲资料查询可并行。|
|Web|`frontend/together-sync.js` 提供 `SyncClock`、`SyncController`、`NetworkHealth`、`queueWaitInfo`、`findDuplicateSong` 与分阶段重连 `RoomLink`；`together-player.js` 管理个人快照恢复、智能 `READY` 上报、有界 Range 预加载、弱网音质适应及 MediaSession 隔离；`together.js` 与 `together.css` 提供分区局部刷新、聊天草稿/发送状态与重试、重复点歌提醒、排队预计时间与网络详情。|
|Android|主项目 `android/app` 的 `PlaybackService` 持有单实例 `AudioInterruptionController`、`LocalPlaybackGate`、`PlaybackPreloadCache`（Media3 `SimpleCache`）、`AdaptiveQualityController` 与 `TogetherPlayer`。`TogetherWire`（分阶段重连与能力协商）、`TogetherClock.SyncCalibrator`（弱网缓冲恢复与迟滞校准）、`TogetherChatState`（内存草稿与发件箱）、`TogetherQueueEstimator`（去重与排队预计时间）、`TogetherNetworkHealth`（网络健康度窗口）与 `TogetherDialog`（脏键分区刷新 + `DiffUtil`）解耦协作。|

## 一致性与时钟

服务器以启动时的 Unix 时间与单调时钟差值作为时间原点。所有协议时间以毫秒计。播放时，目标进度等于基准位置加上非负经过时间乘以倍速，最高为曲长。暂停时只使用基准位置。每 250 毫秒检查曲终，自动推进从理论曲终时间算起，避免把调度延迟累积到下一首。曲库只保存整数秒，服务端优先按文件大小与修改时间缓存 Mutagen 实测时长。

客户端认证后连续采样，随后每 15 秒发心跳。用发送和接收时间的中点估计服务器偏移，保留最近九个样本中延迟较低的最多三个，排除大于三秒和相对离群的延迟，并对稳态期间单次高 RTT 抖动做单步 ±120 ms 阻尼。Web 使用 `performance.now`，Android 使用 `SystemClock.elapsedRealtime`。断线采用分阶段重连：0–2 秒静默重试并保持已有缓冲音频播放，2–10 秒展示「正在重连」，在服务端保留期（成员 30 秒 / 房主 60 秒）内将退避上限收敛至 ≤4 秒并带随机抖动；若重连后 `playback_id` 未变且误差较小，绝不强制重新加载整首音频。

常态约每 500 毫秒通过 `SyncCalibrator` / `SyncController` 对齐：
- `< 100 ms`（退出迟滞 `< 65 ms`）：恢复基础倍速，不干预。
- `100–300 ms`：±2% 轻微变速；`300–800 ms`：±4.5% 追赶。
- `800–1500 ms`：结合剩余可播放缓冲与误差收敛趋势决策，缓冲不足时平滑追赶而非盲目跳转。
- `> 1500 ms`：在冷却期（常规 2.2 秒 / 弱网 3.5 秒）与相近目标去重保护外执行一次校准；缓冲期间暂停普通校准，缓冲恢复后设置 750–1500 ms 观察保护期，杜绝「缓冲 → 跳转 → 再缓冲」死循环。
- 用户主动拖动、切歌或新播放实例变更绕过自动冷却立即生效。关闭动态变速后在 `≥ 350 ms` 处受控重定位。同步指标基于播放器时间线，扬声器和蓝牙输出延迟不在该测量内。

## 播放隔离、音频中断与预加载

- **统一本机播放门控（Android `LocalPlaybackGate` + `AudioInterruptionController`）**：关闭 Media3 自动焦点与 noisy 逻辑，由 `AudioInterruptionController` 统一持有 `AudioFocusRequest`（以 `FocusState` 区分 `NONE/GRANTED/DUCKED/WAITING_DELAYED/LOST_TRANSIENT`，周期同步或切歌不重置有效 Duck 音量直至收到 `AUDIOFOCUS_GAIN`）、`ACTION_AUDIO_BECOMING_NOISY` 与 `AudioDeviceCallback`（仅识别有线/USB/蓝牙 A2DP/BLE 耳机等外部媒体输出，不因蓝牙手表/键鼠断开误停，无需新增任何敏感权限）。所有可能发声的路径必须通过 `LocalPlaybackGate.canEmitAudio()` 校验，各项阻止原因（`USER_PAUSED`、`LOCAL_AWAY`、`AUDIO_FOCUS_TRANSIENT`、`AUDIO_FOCUS_PERMANENT`、`OUTPUT_DEVICE_LOST`、`WAITING_FOR_SYNC`、`QUEUE_EMPTY`、`SESSION_ENDED`）独立增删并受会话 `epoch` 保护——无论当前处于正常播放、房间暂停、等待点歌、预缓冲还是通话中，拔出耳机均立即记录 `OUTPUT_DEVICE_LOST` 防外放（与“是否允许重连自动恢复”独立判定），通话结束绝不解除拔出耳机保护；本机中断或暂时离开时上报 `READY(standby)` 不阻塞全房预缓冲，恢复收听时（包括歌曲已经开播后）主动上报 `READY(active)` 重新参与后续统一预缓冲且不会将未缓冲的新歌误标为 `ready`。耳机物理键、锁屏与通知栏媒体控制默认仅作用于本机（可在设置中按房间权限切换）。
- **下一首音频真实预加载**：Android 使用 Media3 `SimpleCache`（24 MB LRU）+ `CacheWriter` + 按 `uid:path:quality` 隔离的 `CacheKeyFactory`，在当前歌曲临近结束且缓冲充足时按音质上限（512 KB–2.5 MB）预拉取权威下一首前缀字节，切歌时 `CacheDataSource` 直接复用已缓存 `[0..N-1]` 字节零重复下载；Web 通过带 `Range: bytes=0-...` 的有界 `fetch` 配合后端 `Cache-Control: private, max-age=300` 预热，不产生虚假播放记录，支持关闭 / 智能预加载 / 仅 Wi-Fi 设置。
- **弱网智能音质适应**：区分用户长期「首选音质」与单曲临时「实际音质」，基于真实 `/api/stream/` 下载吞吐、30 秒重缓冲次数/时长与首帧卡顿决定单级降级（15 秒降级冷却防震荡、单曲手动锁优先生效），网络稳定 45 秒后于下一首平滑恢复首选音质，绝不修改其他成员音质。
- **聊天发件箱与内存草稿**：发送消息携带 `client_id` 立即展示 `SENDING`，服务端确认后无缝合并去重，失败保留原文并支持重试/编辑/复制/删除；未发草稿与光标位置按 `(uid, room_id)` 缓存在会话内存中，切页、收起弹窗、切歌、重连与 Activity 重建均保留，退出房间或切换账号即清空，不长期明文落盘。
- **个人播放统计与授权隔离**：个人播放统计与最后播放记录在房间模式下暂停写入。不会把房间身份写成曲库权限，也不共享其他用户的 JWT。没有新的音频授权途径。

## 容量和失效方式

默认 500 个房间上限、每间 10 人、每 IP 32 条连接、队列 200 条、历史 30 条、消息和系统事件共 40 条。每次状态变更发送完整快照，带宽随队列长度和在线设备数增加。此上限属于保护设置，实测并发规模见[测试报告](TOGETHER_TEST_REPORT.md)。

普通成员和房主离线分别保留 30 秒和 60 秒。最后一台设备退出才移除成员。房主失去资格后优先选在线管理员，再选在线成员。最后一名成员移除后，空房在五分钟内回收，不能凭旧邀请进入空房。解散立即回收。进程重启会丢失房间、聊天和邀请。需要水平扩展时必须先设计共享状态、统一排序和跨进程广播。
