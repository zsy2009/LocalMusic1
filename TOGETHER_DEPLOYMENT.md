# Together V1.0 部署与升级

## 2.2.0 Beta 当前状态（2026-12-28 UTC+8）

已上线。中继补丁已应用（原配置备份 `/var/backups/musiccloud-backup-hnqevffp/music.yuzusoft.cn.https.conf`），`together.disabled` 已移除，`v2.2.0` 已发布为 GitHub Latest，App 内清单已同步并完整下载校验。紧急停用见[回滚方案](TOGETHER_ROLLBACK.md)：重新创建空的 `backend/data/together.disabled` 即可，无需重启。以下为当时的执行步骤，保留作记录，不要重复执行。

## 2.2.0 Beta 发布现场（历史）

家庭监听器和 Web 静态文件已就绪。一起听因公网 Upgrade 未通过而保持停用。应用内及 GitHub 尚未发布 Beta。旧环境使用的 Windows 反向隧道只有端口转发权限。以下操作需要在已确认身份的中继管理会话执行。

1. 将 [enable_together.py](deployment/public/enable_together.py) 置于中继管理目录。单个文件即可使用。在该目录用 `sudo python3 enable_together.py` 预览差异。它只接受已有代理认证、TLS 校验和真实 IP 的标准站点配置。若现场配置不同，先人工对照 [HTTPS 模板](deployment/public/music.yuzusoft.cn.https.conf)，保留现场证书与路由。
2. 确认差异仅为两条 map 和两个代理头。执行 `sudo python3 enable_together.py --apply`。脚本在 /var/backups 保留原配置，通过 nginx -t 后平滑重载，失败时恢复。无须修改隧道或开放新端口。
3. 一起听仍关闭时，公网 `/api/ws` 的 WebSocket 握手应从 404 变为 403。条件符合后移除 Windows 项目里的 `backend/data/together.disabled`。用项目 Python 从 deployment/android 目录运行 `python -c "import publish_release as r; r.check_together()"`，需要 101 和 AUTH_REQUIRED 两项通过。失败时立即恢复停用标记，个人播放保持可用。
4. 用受控账号验证实际房间和个人播放。验证升级目标范围。当前更新系统只同步 Latest，发布到该通道会向全部用户展示 2.2.0 Beta。独立预发布需要另行安排渠道，勿直接调用默认发布脚本。
5. 双渠道发布范围确认后，使用已签名 APK 和原日期，`python deployment/android/publish_release.py android/app/build/outputs/apk/release/MusicCloud-20261227-v2.2.0.apk --date 20261227 --notes deployment/android/release-notes/2.2.0.md`。核实源码与包对应、清单版本码 35，检查 GitHub 和 App 内实际下载文件的大小与 SHA-256。发布脚本会推送版本标签并设置 Latest。请勿在未确认范围时执行。

本轮家庭服务启动时通过 `backend/data/android/skip-schema-init` 阻止原建表逻辑，已在新服务就绪后移除。此临时文件仅适用于已存在完整表结构的家庭监听器。

## 完整环境部署参考

先在隔离环境演练，检查[测试报告](TOGETHER_TEST_REPORT.md)中的待验收项并准备[回滚](TOGETHER_ROLLBACK.md)。

## 1. 确认版本和隔离环境

1. 记录当前就绪版本的 Git 提交、Web 静态目录、依赖清单、Windows 服务启动参数和中继配置。备份必须保留原有文件权限。禁止将 .env、数据库、证书、代理凭据、签名密钥或 Android 配置目录写入仓库。
2. 以 `feature/together` 的经审核提交构建独立候选目录，保留旧版本。服务直接挂载 frontend 静态文件，运行中的实例若指向开发目录，应在演练前确认静态文件来源。不要在运行目录直接切分支。
3. 需要 Windows、Python 3.12、ODBC Driver 17、现有 SQL Server 用户及曲库、可用的 FFmpeg/ffprobe。Together 没有新增表和迁移。注意旧版 `backend/main.py` 在导入时会运行原有 init_db_schema。隔离演练使用独立数据库副本及仅限测试的账号，禁止让测试进程连接正式库。
4. 在独立环境安装 `backend/requirements.txt`，新增 `websockets>=15,<17`。保留现有环境快照便于回退。现有启动器会将项目 .venv 的 site-packages 加入 PYTHONPATH，验证实际启动器能解析到新增依赖。

```powershell
$python = 'C:\ProgramData\MusicCloudPython\python.exe'
& $python -m venv .venv
& .\.venv\Scripts\python.exe -m pip install -r backend/requirements.txt
& .\.venv\Scripts\python.exe -m pip check
& .\.venv\Scripts\python.exe -B -m unittest discover -s backend -p 'test_*.py' -v
```

这些命令用于新的候选目录。集成测试会在导入主应用前替换数据库工厂，并验证 pyodbc.connect 没有被调用。

## 2. 单一房间入口

统一入口为 `wss://music.yuzusoft.cn/api/ws`。Web 使用页面同源地址，Android 使用 BuildConfig.HTTPS_HOST。两者必须到达同一个进程。

- 复用 `deployment/android/start-home.ps1` 的 Uvicorn + TLS 监听器和现有 SSH 反向隧道。默认回环 HTTPS 端口 8444，经中继回环 18443 转发。保持单 worker，检查 WEB_CONCURRENCY 未被设为大于 1，保留 `--no-proxy-headers --no-access-log`。禁止把上游回环监听直接暴露到公网。
- `backend/run_public.py` 的 IPv4 和 IPv6 独立子进程明确关闭 Together。独立管理面板等其余启动入口也应设置 `MUSICCLOUD_TOGETHER=0`。禁止把多个内存服务负载均衡到同一域名。
- `MUSICCLOUD_TOGETHER` 默认为开启，0、off、false 关闭。`backend/data/together.disabled` 文件存在时优先关闭。首次切换建议先保留该文件，确认个人播放和管理功能正常后再启用。
- `MUSICCLOUD_TOGETHER_ORIGINS` 为浏览器可信来源精确列表，逗号分隔，默认 `https://music.yuzusoft.cn`。自托管时包含端口和协议，不带末尾斜杠，不要设为通配符。
- 公网监听器必须配置 MUSICCLOUD_ANDROID_STATE。仅信任通过回环地址到达、代理凭据正确且带唯一有效客户端地址的 WebSocket 握手。复用已有密钥派生流程，客户端不接触代理密钥。

## 3. Nginx 与双栈

审核 [HTTPS 模板](deployment/public/music.yuzusoft.cn.https.conf) 和[现有中继部署说明](deployment/public/部署说明.md)。模板最上方两个 map 必须在 http 上下文，只引入一次。仅 /api/ws 使用 Upgrade 和 Connection 升级，其余请求保持原转发方式。保留 HTTP/1.1、上游 TLS 名称与 CA 校验、Host、真实 IP、代理凭据 include、更新路由、禁用访问日志及反向隧道。读超时 180 秒，应用心跳 15 秒，SSH 保活 15 秒。无需额外开放公网 WebSocket 端口。

中继已具备 IPv6 地址、防火墙和 HTTPS 连通性后，才启用模板中的 IPv6 listen 并验证 AAAA。中继内部到家庭主机可继续使用原 IPv4 回环隧道。已有 SSH 转发是 TCP 隧道，不需要新增协议服务。

在中继测试目录验证 include、证书路径和配置，再执行 `nginx -t`。经过批准后才平滑重载。确认浏览器升级响应为 101，未认证连接五秒内关闭，错误代理和被封禁 IP 在握手前被拒绝。测试日志中不要保留 URL 查询令牌、邀请或聊天正文。

## 4. 验收与切换

1. 启动候选监听器，验证现有用户登录、曲库、个人播放、Range 206、两种音质、后台管理和旧 Android 登录。查询 `GET /api/together/config`，停用时返回 enabled=false。
2. 测试服移除停用标记，刷新页面，使用两个受控测试账号验证邀请、切歌、离开、刷新恢复和管理员封禁。通过桌面网络和移动网络检查双栈 WSS。
3. 使用主工程的 JDK 17、SDK 35、Build Tools 35.0.0 及 Gradle 8.13 构建 Debug。通过 `-PmusiccloudHttpsHost=测试域名` 指向可信 HTTPS 测试站点，避免使用正式账号。实机覆盖见测试报告。
4. 完成测试并获得最终上线确认后再切换正式入口、启用功能和监控。观察握手失败、房间退出、超时、SQL 响应时间、转码排队、内存和带宽。发现异常时优先停用 Together。
5. 2.2.0 Beta 已在本地签名。后续稳定版须使用更高的 versionCode，重新签名和验证双渠道。
