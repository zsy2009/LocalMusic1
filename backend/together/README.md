# MusicCloud Together M1-01 连接协议

这是 M1-01 的连接层说明。V1.0 的房间、播放、权限、聊天及补充错误码见[当前协议](../../TOGETHER_PROTOCOL.md)。路由为 `/api/ws`，不接受查询参数。

## 接入条件

- 公网客户端使用 `wss://music.yuzusoft.cn/api/ws`。这是目标地址，M1-01 未部署公网路由。隔离测试使用 `ws://127.0.0.1:<临时端口>/api/ws`。
- 浏览器的 `Origin` 必须精确匹配 `MUSICCLOUD_TOGETHER_ORIGINS` 中的一个来源。该环境变量用逗号分隔，设置后覆盖默认值 `https://music.yuzusoft.cn`。填写协议、主机和可选端口，省略路径和末尾斜杠。原生客户端可省略 Origin，同样需要 JWT。
- 配置了 `MUSICCLOUD_ANDROID_STATE` 的公网监听器只接受来自回环地址、携带有效代理凭据及单个合法 `X-Real-IP` 的 WebSocket 握手。凭据只由可信反向代理注入，客户端不持有。后端使用 `--no-proxy-headers`，由 `PublicProxyHeaders` 校验代理并恢复客户端地址。没有配置代理密钥的直连模式采用 ASGI 对端地址。
- IP 在升级前按 `stream` 范围检查。SQL Server 中的 `all` 和 `stream` 封禁均生效。来源、代理、IP、连接数或数据库检查失败时拒绝升级，Uvicorn 返回 HTTP 403，此时没有 WebSocket 消息。原有 HTTP 直连规则保持不变。
- 公网启用前需要另行安装依赖、配置 Nginx 转发 Upgrade 和 Connection，保留原有上游 TLS 校验及代理凭据，并验证 WSS。测试环境不需要公网配置。

## 消息顺序

每条应用消息为一条 UTF-8 JSON 文本消息，最多 8192 字节。类型区分大小写。所有服务端消息都包含 Unix 时间戳 `server_time_ms`，单位为毫秒。客户端不要记录令牌、拼接令牌到 URL 或将其放入日志。

1. 连接升级后 5 秒内完成认证。首条消息只允许以下两个字段，使用现有登录签发的 access token。

   ```json
   {"type":"AUTH","access_token":"<access_token>"}
   ```

2. 服务端验证签名、过期时间、用户是否存在且启用，以及 IP、用户 ID 和用户名封禁。认证成功才会登记连接。一个用户可以有多个独立的 `connection_id`，重连会分配新 ID。

   ```json
   {"type":"AUTH_SUCCESS","connection_id":"f4781c706c9140139d8c4c6659f06cfc","user_id":7,"heartbeat_timeout_ms":60000,"server_time_ms":1800000000000}
   ```

3. 客户端建议每 20 秒发送一次 `{"type":"PING"}`。服务端回复以下消息。连续 60 秒无应用层心跳会断开，底层 WebSocket Ping/Pong 帧不能替代 JSON 心跳。

   ```json
   {"type":"PONG","server_time_ms":1800000020000}
   ```

4. 服务端每 30 秒复查 IP、账号状态、身份对应关系和封禁。访问令牌到期也会触发关闭。正常关闭、异常断网被检测到、超时和任务取消都会回收对应连接。用户退出时客户端应主动关闭连接。
5. 令牌到期后，客户端通过原有 HTTPS 刷新流程获取新访问令牌，再建立新连接。不要在已认证连接上重复发送 AUTH。网络错误或服务暂时不可用时建议进行带随机抖动的指数退避重连。封禁或错误凭据需要先解决权限问题。

## 错误与关闭

升级后的协议错误会尽量先返回一条 ERROR，再以表中代码关闭连接。网络中断时可能只收到断开事件。错误消息不包含数据库详情、封禁原因或令牌。

```json
{"type":"ERROR","code":"AUTH_TIMEOUT","server_time_ms":1800000005000}
```

| 错误码 | 关闭码 | 含义 |
|---|---:|---|
| TEXT_REQUIRED | 1003 | 收到二进制消息 |
| MESSAGE_TOO_LARGE | 1009 | 超过应用消息上限 |
| INVALID_MESSAGE | 4400 | JSON 或字段结构错误、重复认证、未知指令 |
| AUTH_REQUIRED | 4401 | 首条消息类型不是 AUTH |
| INVALID_TOKEN | 4401 | 访问令牌无效、缺少必要声明、传入刷新令牌或用户不存在 |
| TOKEN_EXPIRED | 4401 | 访问令牌已过期 |
| FORBIDDEN | 4403 | 账号已禁用、存在有效封禁或账号身份发生变化 |
| AUTH_TIMEOUT | 4408 | 超过认证时限 |
| HEARTBEAT_TIMEOUT | 4408 | 超过心跳时限 |
| RATE_LIMITED | 4429 | 已认证连接在一秒计数窗口内超过 10 条消息 |
| SERVICE_UNAVAILABLE | 1011 | 身份检查或内部服务异常 |

## 运行边界

每个进程中同一 IP 最多占用 32 个连接名额，包含待认证连接。连接由 `app.state.together.connections` 在单个事件循环内管理，`for_user(user_id)` 返回该用户当前连接的快照。进程重启会清空这些状态。多进程、不同监听端口之间尚未共享连接或广播消息。

SQL 查询使用现有的 `fetch_active_ban` 和 `load_auth_user`。每次检查都在线程中申请并释放连接，ODBC 登录及单次查询超时均为 5 秒，异步检查另有 5 秒总等待上限。数据库不可用时禁止接入或终止连接。没有增加表或列。

## 隔离测试

在仓库根目录用 Python 3.12 运行以下 PowerShell 命令。测试使用临时代理密钥、临时令牌、模拟 SQL 查询结果和本机随机端口。导入 `main` 前屏蔽 .env 加载和真实数据库驱动，导入阶段的迁移调用只作用于模拟对象。测试结束时断言驱动未被调用。

```powershell
$venv = Join-Path ([System.IO.Path]::GetTempPath()) ("musiccloud-together-" + [guid]::NewGuid())
& 'C:\ProgramData\MusicCloudPython\python.exe' -m venv $venv
$python = Join-Path $venv 'Scripts\python.exe'
& $python -m pip install -r backend/requirements.txt
& $python -B -m unittest discover -s backend -p 'test_together.py' -v
```

将测试文件匹配模式换为 `test_*.py` 可运行后端现有回归测试。真实 SQL Server、外部 TLS 终止和公网代理链路需要独立集成验证。
