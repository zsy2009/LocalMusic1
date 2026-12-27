# Together V1.0 候选版本变更记录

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
