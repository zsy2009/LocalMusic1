# Together V1.0 开发进度

当前集成分支为 `feature/together`（已推送远端同名分支；`main` 保持 `2.1.11` 未动）。**2026-12-28（UTC+8）MusicCloud 2.2.1 Beta（versionCode 36）已在 2.2.0 Beta 上线基础上完成双渠道更新发布**：重做 Android「一起听」为固定顶底 + 原生封面播放列表 + Telegram 风格气泡聊天（含底部内嵌输入与「↓ 最新消息」悬浮回底），并修复全应用进度条/拖动条在自定义主题色下残留默认绿色的问题，Android 与跨端全量测试 `39/39` 零跳过通过。

## 2.2.0 Beta 上线记录（2026-12-28 UTC+8）

1. 00:07 只读复核：HEAD `aaca648`，远端无 v2.2.0；归档 APK、清单、补丁摘要与交接一致；公网 WSS 404。
2. 运维经阿里云命令助手应用 `enable_together.py`（备份 `/var/backups/musiccloud-backup-hnqevffp/`，新配置 SHA-256 `f00c0ca2…a1a2`），WSS 由 404 变为停用时的 403。详见归档 `RELAY_PRECHECK_426e9b70.md`。
3. 隔离 worktree（`%LOCALAPPDATA%\MusicCloudAndroid\together-qa-220-20261228`，独立 venv，不连生产库）回归全部通过，见[测试报告](TOGETHER_TEST_REPORT.md)。
4. 00:37 移除停用标记，`check_together()` 通过。00:41 受控测试账号公网冒烟：认证配置 enabled=true，两条连接 AUTH_SUCCESS，建房、邀请、加入、点歌、播放、暂停、暂停拖动、下一首、聊天、离开、解散全部同步，个人播放 Range 206 正常。
5. 00:41–00:44 `publish_release.py --date 20261227 --wait 300` 成功。随后独立完整下载比对：本地、GitHub、App 内三方大小 8757152、SHA-256 `babf8ee4…69fc` 一致；Release 标题 “MusicCloud 2.2.0 Beta”，非 prerelease，为 Latest。
6. 仍未验证：真实手机覆盖升级与后台播放、Web↔Android 公网实机互通、两个不同账号的公网互通、连续 2 小时真实网络误差。

## 2.2.0 Beta

1. 已验证本机 HTTPS、SQL Server 三张表所需字段（零行查询）、公网就绪接口 200、未登录配置接口 401。部署时跳过建表逻辑，启动后已移除临时标记。只重启了 8444 对应的 Uvicorn 子进程，原启动器自动恢复隧道。
2. （历史）当时公网 WSS 仍被作为普通 HTTP 请求处理，需中继管理会话应用 [Upgrade 补丁](deployment/public/enable_together.py)。已于 2026-12-28 完成，见上。
3. （历史）当时本地已构建和校验签名包，尚未发布。已于 2026-12-28 按用户确认的全量双渠道范围发布。

## M1 至 M7 历史记录

|阶段|实现及验证|
|---|---|
|M1-01|继承本地提交 b1121bf。认证、代理、封禁、心跳、多设备和连接清理，基线 21 项测试通过。|
| M1-02 | 单进程房间管理、邀请、角色、在线保留及回收。25 项后端测试通过。 |
| M2-01/M4/M5-03 | 服务端权威时间线、队列、权限及限量聊天。真实双连接并发切歌及全套 30 项测试通过。 |
| M1-03/M1-05 | 心跳 RTT、重连、单调时间和动态调速模拟通过。统一入口与 Nginx 模板已准备，未更改线上服务。 |
| M1-04/M2-02/M2-03/M2-04/M5-01 | Web 侧栏、调试面板、播放器适配与恢复。双 Chrome 上下文桌面和窄屏联调通过，单次本机采样差 136 ms，使用临时 WAV。 |
| M3/M5-02 | Android 服务、MediaSession、焦点处理与原生房间界面。Debug 构建成功，原有 30 项 Android 单测通过；实机待验证。 |
| M6-01 | 本机跨端协议联调通过。Chrome 和两个运行 Android TogetherWire 的 Robolectric/OkHttp 客户端验证切歌、拖动、消息、重连和继续播放。 |
| M6-02 | 2、5、10 人三间房，17 条真实回环连接，广播中位 5.81 ms、最大 35.53 ms。2200 次内存加入退出、两小时加速时间线通过。 |
| M6-03 | 加入运行时停用标记和账号恢复，修复暂停后快速拖动时的版本竞争。两套 Python 环境各 34/34，Android 全套 34/34，双端回环 WSS、临时 FFmpeg 和双 Chrome 回归通过。 |
| M7 | 八份文档、模板解析、回滚与测试清单完成。尚未部署、发布、合并或远程推送。 |

## M7 交付时结论

本地候选版本已具备进入预发布验收的条件。上线仍待真实 SQL Server 副本、目标中继配置与 SSH 长连接、实际 Android 设备和公网连续播放验收。本机仅测试了虚拟两小时时间线。Android 使用 Robolectric 和实际 OkHttp 连接，没有把 JVM 测试记为实机播放。调试包只保存在本地构建目录。

## M7 验收计划

1. 按[测试报告](TOGETHER_TEST_REPORT.md)重跑可重复测试，准备独立测试数据库、测试域名、两部手机和浏览器。核实环境中的原有建表逻辑不会指向生产数据库。
2. 根据[部署说明](TOGETHER_DEPLOYMENT.md)演练，验证随时停用与[回滚](TOGETHER_ROLLBACK.md)。
3. 记录真实设备误差、后台与锁屏行为、弱网恢复和长时间资源指标。有阻断项时继续修复并回归。
4. 完成实机和运维验收后提交上线确认。取得批准前保持生产配置、正式流量、远程仓库和 Android 发布渠道不变。

代码导览见[架构](TOGETHER_ARCHITECTURE.md)及[协议](TOGETHER_PROTOCOL.md)。使用说明见[用户指南](TOGETHER_USER_GUIDE.md)，本地实现记录见[变更记录](TOGETHER_CHANGELOG.md)。
