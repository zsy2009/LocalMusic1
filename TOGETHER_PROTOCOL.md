# Together V1.0 通信协议

## 连接及认证

登录后用 Bearer 访问 `GET /api/together/config`，返回 `{"version":1,"enabled":true}`。浏览器使用同源 `/api/ws`，原生应用使用构建指定的 HTTPS 主机。公网连接必须使用 WSS。查询参数、未授权来源、无效代理凭据、受限 IP 和超额连接在升级前被拒绝。原生客户端可以没有 Origin。单帧应用消息为不超过 8192 字节的 UTF-8 JSON 对象。协议大小写敏感。服务器在每个顶层响应附上 `server_time_ms`。

```json
{"type":"AUTH","access_token":"<access-token>"}
{"type":"AUTH_SUCCESS","connection_id":"<connection>","user_id":7,"heartbeat_timeout_ms":60000,"protocol_version":1,"capabilities":["ready","chat_ack"],"server_time_ms":1800000000000}
{"type":"PING","client_ms":17522}
{"type":"PONG","client_ms":17522,"server_time_ms":1800000001000}
```

首帧只接受 AUTH（保持仅含 `type` 与 `access_token` 两个字段以向后兼容旧版服务端），五秒内完成。`AUTH_SUCCESS` 新增可选 `protocol_version` 与 `capabilities` 字段用于能力探测。不要将 JWT 放在 URL、日志或聊天里。凭据刷新走既有 HTTPS 登录系统，不能在连接中重复 AUTH。客户端每 15 秒发 PING，`client_ms` 是可选的单调毫秒整数，服务器原样返回。连续 60 秒无应用心跳会关闭连接。认证后每秒最多 10 条应用消息，包含心跳。

## 消息与版本

每个请求使用字符串 `type`。除 CREATE、JOIN、RESUME_ROOM、RECOVER 和心跳外，房间命令都带 `room_id`。除上述命令以及 GET_STATE、LEAVE 外，还需非空 `request_id`，最长 80 字符，建议 UUID。服务端为每个成员保留最近 128 个成功变更 ID。重发会得到当前快照。CREATE 已有房间时拒绝，响应丢失可发 RECOVER。

变更成功后向所有房间设备发送 `{"type":"STATE","state":{...}}`。提交者的普通变更快照另带顶层 `request_id` 确认。读取完整快照而非合并旧队列。只接收当前连接、同一房间且 `seq` 不小于本地值的消息。遇到 STALE 时丢弃本地待执行操作，采用后续 STATE，不自动覆盖别人的操作。

```json
{"type":"CREATE","preset":"host","songs":[101,102],"index":0,"position_ms":12000,"playing":true}
{"type":"INVITE","room_id":"<id>","request_id":"invite-1"}
{"type":"JOIN","room_id":"<id>","invite":"<private-code>"}
{"type":"SEEK","room_id":"<id>","request_id":"seek-1","revision":1,"position_ms":35000}
{"type":"ADD","room_id":"<id>","request_id":"add-1","song_id":103}
```

### 房间命令

|类型|字段与处理|
|---|---|
|CREATE|可选 preset、songs（最多 200 个正整数歌曲 ID）、index（从 0 开始）、position_ms、playing、supports_ready（布尔值，声明支持智能预缓冲握手）。省略歌曲可创建空房。|
|INVITE / ROTATE_INVITE|房主专用。只向请求者返回 INVITE，含 room_id、invite、expires_at_ms。获取过期邀请时自动续发。轮换后旧凭证失效。|
|JOIN|room_id、invite、可选 supports_ready。链接为 `https://music.yuzusoft.cn/#together=<room_id>.<invite>`，凭据有效 24 小时。|
|RECOVER / RESUME_ROOM|根据已认证账号恢复仍存在的成员资格，支持可选 supports_ready。后者要求 room_id 匹配。|
|GET_STATE|仅向请求者返回当前 STATE，支持可选 supports_ready。|
|READY|可选智能预缓冲上报：`room_id`、`request_id`、`playback_id`、`status`（`ready` \| `standby` \| `active` \| `failed`）。严格绑定当前已认证设备及当前快照的非空 `playback_id`（包括 `WAITING` 等待周期生成的独立等待标识）；区分“设备参与收听（`standby` / `active`）”与“当前曲目缓冲就绪（`ready` / `failed`）”：`WAITING` 状态下仅接受 `standby` 与 `active`，拒绝 `ready`/`failed`，确保恢复收听不会将下一首误标为已缓冲，且旧曲目或旧等待周期的迟到消息均被静默忽略、不触发额外广播。|
|LEAVE|当前设备离开，最后一个设备主动离开即移除成员。返回 LEFT。|
|CLOSE|仅房主。全部设备收到 LEFT，reason 为 CLOSED。|
|KICK|user_id。房主可移出非房主成员，管理员只能移出普通成员。目标的所有设备收到 LEFT，reason 为 KICKED，自动撤销原邀请。|
|TRANSFER / ADMIN|房主指定 user_id。转让目标须在线。ADMIN 另带 enabled 布尔值。|
|SETTINGS|房主可传 preset、rights 字符串数组和 chat 布尔值。仅修改聊天时也传当前 rights。省略 rights 时使用预设值。|
|CHAT / EMOJI|text，分别最多 240 和 12 字符，支持可选 `client_id`（最长 80 字符）用于客户端消息级幂等去重；重复 `client_id` 不重复插入也不重复计入限流。每个账号五秒内最多四条独立消息。|
|DELETE_MESSAGE|id。房主、管理员或发送者可删除聊天或表情。|
|VOTE|playback_id。每个在线账号一票，超过在线账号一半通过。私人电台的普通成员无投票权。|

### 播放和队列

|类型|参数|普通成员所需权限|
|---|---|---|
|ADD|song_id，并发安全尾插。host、shared 空队列收到点歌后自动开播。|add|
|PLAY|song_id、revision。将新条目插到当前项之后，立即切到该条目。|skip|
|PLAY_NEXT|song_id、revision、queue_revision。插入当前项之后。|manage|
|SELECT|entry_id、revision。将已有项移到下一首并立即切过去，保留点播人和条目 ID。|skip|
|NEXT / PREVIOUS|revision|skip|
|PAUSE / RESUME|revision|pause|
|SEEK|revision、position_ms，范围为 0 至曲长|seek|
|RATE|revision、playback_rate，0.5 至 2|manage|
|MODE|revision、mode。host、shared 固定 order，radio 可选 loop、order、one、shuffle、turn。|manage|
|REMOVE|queue_revision、entry_id。只能取消待播条目。|房主或该条目的点播账号|
|MOVE|queue_revision、entry_id、目标 index，从 0 开始。host、shared 不可移动当前项或占用第 0 位。|manage|
|CLEAR|queue_revision|房主|
|ENDED|当前 playback_id，且正在播放并距曲终不超过 250 毫秒。服务器也会自行推进。|已加入成员|

权限仅作用于本房间。owner 与 admin 具有全部五项播放权限。shared 预设开放全部五项，host 仅开放 add，radio 默认不开放。设置的新权限以 STATE.rights 为准。用户不能把房间权限用于读取未获授权的媒体。

### STATE.state

|字段|说明|
|---|---|
|room_id、owner_id、created_at_ms、capacity|房间、房主、创建时间及容量|
|seq、revision、queue_revision|广播序号、播放修订号、队列修订号。聊天不改变播放修订号。|
|members|成员数组，含 user_id、name、avatar、role、online、devices 及可选 `ready_state`（`online` \| `preparing` \| `ready` \| `away` \| `offline`）。role 为 owner、admin、member。|
|preset、rights、chat|房间预设、成员权限、聊天总开关|
|song_id、playback_id、playing、playback_rate|歌曲 ID、每次进入曲目或进入 `WAITING` 等待周期（含初始空房、自然耗尽、清空队列）均分配唯一非空 24 位十六进制实例标识、播放布尔值、房间倍速|
|position_ms、updated_at_ms、progress_ms|基准位置、基准服务器时间、生成快照时的位置。计算时使用前两个字段，避免重复叠加。|
|start_at_ms、playback_phase、prepare|预缓冲阶段 `start_at_ms` 为统一开播服务器时间（等于 `updated_at_ms`）；可选 `playback_phase` 为 `WAITING` \| `PREPARING` \| `SCHEDULED` \| `PLAYING` \| `PAUSED`；可选 `prepare` 含 `playback_id`、`revision`、`started_at_ms`、`deadline_at_ms`、`start_at_ms`、`ready_count`、`participant_count`、`locked`。|
|mode、queue、current、next、history|队列项有 entry_id、song_id、duration_ms、user_id、name。current 或 next 可为 null。历史最近 30 项。|
|votes、events|票对应用户 ID 列表及最近 40 个事件。事件有 id、at_ms、kind、user_id、name、text，聊天/表情事件另附可选 `client_id`。kind 为 JOINED、LEFT、OWNER、REQUEST、CHAT 或 EMOJI。REQUEST 的 text 为歌曲 ID 字符串。|

### 点歌队列

host、shared 的当前项固定在队首，其后为待播项。切歌或自然结束后，原当前项进入 history，queue_revision 递增。队列耗尽时 current 和 next 均为 null，playing 为 false，`playback_phase="WAITING"`，房间仍可接收点歌。取消点歌按 entry_id 区分同曲的多次点播，按 user_id 校验点播人。

### 智能预缓冲与同步开播（向后兼容 V1）

从零开始播放时，服务器进入准备阶段（`playing=false`，`start_at_ms` 有值）：

- **全员支持 `READY`**：最短准备时间 `500 ms`，全员就绪后按 `max(started + 500ms, now + 350ms)` 锁定统一开播时间（`playback_phase="SCHEDULED"`）；若存在慢速成员，最晚等待上限为 `4000 ms`（含开播余量），超时即放行已就绪成员，绝不无限阻塞全房。
- **有效参与者排除**：已离线、主动离开、上报 `standby`（暂时离开 / 来电或耳机断开等本机中断 / 浏览器自动播放受限）或 `failed` 的设备不阻塞全房；同一账号多设备在 `1500 ms` 内需齐备、超过 `1500 ms` 任一设备就绪即可放行。
- **新旧版本四向兼容**：
  - 纯旧客户端房间：维持原固定 `1500 ms` 预缓冲。
  - 新旧混合房间：保留 `1500 ms` 旧端保护下限，同时允许慢速新端最长延至 `4000 ms`。
  - 新客户端连旧服务端：若 `AUTH_SUCCESS.capabilities` 不含 `ready` 且无 `prepare` 字段，新端不发送 `READY`，直接沿用 `start_at_ms` 倒计时开播。
  - 旧客户端连新服务端：忽略未知可选字段，依赖 `start_at_ms` 与到点二次 `STATE` 正常开播。

切歌、暂停、跳转、清空和离开房间时立即取消旧的准备计划。从歌曲中途恢复播放或中途加入正在播放的房间不会重新触发全房预缓冲。

### 音频流缓存头

`/api/stream/{song_id}` 响应补充 `Cache-Control: private, max-age=300` 与 `ETag`，配合 HTTP `206 Partial Content` 支持 Web 有界预加载与 Android Media3 `SimpleCache` 复用，不削弱鉴权或允许共享缓存。

## 错误

业务错误返回 `{"type":"REJECT","code":"STALE","request_id":"..."}`（当请求包含有效 `request_id` 时原样回显，便于客户端精确定位失败消息或操作），连接可复用。

- 身份与成员状态包括 NOT_IN_ROOM、ROOM_GONE、MEMBERSHIP_EXPIRED、ALREADY_JOINED、INVALID_INVITE、ROOM_FULL、ROOM_LIMIT、BAD_TARGET、OFFLINE、NO_PERMISSION。
- 参数和播放错误包括 BAD_REQUEST、UNKNOWN_COMMAND、QUEUE_LIMIT、NO_TRACK、SONG_MISSING、CATALOG_UNAVAILABLE、STALE、TOO_EARLY。
- 消息限制包括 CHAT_LIMIT 和 CHAT_DISABLED。

终止连接前尽量发送 ERROR。网络断开时可能仅收到关闭事件。

|关闭码|错误|
|---|---|
|1003、1009|TEXT_REQUIRED、MESSAGE_TOO_LARGE|
|4400|INVALID_MESSAGE|
|4401|AUTH_REQUIRED、INVALID_TOKEN、TOKEN_EXPIRED|
|4403|FORBIDDEN、DISABLED|
|4408|AUTH_TIMEOUT、HEARTBEAT_TIMEOUT|
|4429|RATE_LIMITED|
|1011、1013|SERVICE_UNAVAILABLE、SLOW_CLIENT|

权限复查间隔 30 秒。管理员停用、账号封禁和会话失效时应终止当前房间流程，清理旧播放指令。
