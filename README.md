# PNAS — Personal NAS(纯从零自研)

面向家庭小团队(2–8 人)的私有化网络存储系统:文件存储与多端访问/自动上传、照片视频媒体管理、影音流媒体、集中备份。**内网为主,可选安全外网访问。**

> 定位:自研学习/研究型项目 —— 存储语义、上传协议、权限模型均为自研;技术栈 **Java 21 + Spring Boot + Vue 3 + PostgreSQL + nginx**。

## 当前进度

| 阶段 | 内容 | 状态 |
|---|---|---|
| M0 | 需求分析 | ✅ [requirements-analysis.md](docs/requirements-analysis.md) v0.3 |
| M1 | 架构设计 | ✅ [architecture-design.md](docs/architecture-design.md) v0.3(ADR-01~12) |
| M2 | MVP:账号/ACL/文件管理/分块上传下载/回收站 + Vue Web | ✅ **已合并**(PR #1);[交付与决策](docs/m2-delivery.md) |
| M3 | 媒体:入库/缩略图/时间线/日期相册/直放视频/任务中心 | ✅ **已合并**(PR #2);[交付与决策](docs/m3-delivery.md) |
| M4a | 备份 Agent(设备/PAT + 增量备份三模式 + 运行仪表盘 + 最小恢复/校验 + jpackage) | ✅ **已合并**(PR #3;验收 36/36) |
| M4b | NAS 出站备份、完整性巡检、站内告警与整机恢复 | ✅ 已交付，恢复演练通过，见 [恢复手册](docs/recovery-playbook.md) |
| M5a | 影音媒体库、刮削、直放与 HLS、视频封面与扩展图片缩略图 | ✅ `m5a-streaming` 已交付。[设计](docs/superpowers/specs/2026-12-07-m5a-streaming-design.md) · [验收脚本](scripts/acceptance-m5a.sh) |
| M5b | 安全加固与外网访问 | ✅ 已合并至 `main`（`a803a73`）。[网络与安全](docs/network-and-security.md) · [验收脚本](scripts/acceptance-m5b.sh) |
| M6a | 目录共享、文件操作与安全回收 | 实施中。见 [T2–T9 实施计划](docs/superpowers/plans/2026-12-12-m6a-core-workflows.md)和[验证进度](docs/progress.md)。 |
| M6 整体验收 | 两周试运行与文档 | 尚未开始，按[需求分析 §1.3](docs/requirements-analysis.md) 的 SC-1 至 SC-6 验收。 |

**已实现能力**包括服务端会话 + CSRF、RBAC(仅管理员建用户)与目录级 ACL(默认拒绝/显式 DENY 全链优先)、4 MiB 分块断点续传与 sha256 内容寻址去重、版本化写入(绝不静默覆盖)、回收站恢复、EXIF/MP4 元数据入库、异步缩略图(256/512)、时间线(本地日期分组 + 月桶)、日期相册、图片查看器、直放视频(Range)、任务中心(重试/取消/重建媒体索引)、只追加审计日志与管理员审计页 `/admin/audit`(支持按动作筛选和翻页)。

**M4a 备份 Agent**支持设备一次性令牌(Bearer、仅存哈希)、按 size+mtime+首末块哈希增量、手动/定时/实时(WatchService 防抖)三模式、运行记录与 Web 备份页、`restore`/`verify`(按服务端 manifest 哈希校验)、macOS jpackage 打包(Windows 文档)。

**M4b NAS 出站备份**支持按目标手动或定时备份 PostgreSQL 和引用块，复用目标端块、轮换快照并清理无引用块。管理员可在 Web 备份页管理目标和发起巡检。站内通知覆盖 Agent 失败、出站失败、块缺失或损坏、磁盘空间不足。

**M5a 影音**支持电影、剧集和照片库、从文件名刮削元数据、人工编辑和上传海报。影院页按目录 ACL 显示条目，支持标题搜索和按用户续播。兼容视频走 Range 直放，其余视频可按需转码为 720p/480p HLS。播放票据绑定用户和节点，每次使用时重新校验权限。时间线可生成视频首秒封面及 WebP、HEIC/HEIF、AVIF 的 256/512 JPEG 缩略图。

**M5b 安全与外网访问**提供 PostgreSQL 持久化的账号及 IP 登录保护、个人会话管理和管理员启停账号。禁用账号即时吊销会话与设备令牌。Nginx HTTPS 入口提供 HSTS、安全响应头和 HTTP 跳转。管理员可配置带 HMAC-SHA256 签名的异步 Webhook，默认拦截私网与环回地址。时间线列表、月桶与媒体单条读取遵循相同的 ACL。

[网络与安全指南](docs/network-and-security.md) · [自签证书脚本](scripts/gen-self-signed-cert.sh) · [Compose TLS 覆盖](deploy/docker-compose.tls.yml) · [M5b 验收脚本](scripts/acceptance-m5b.sh)

## 质量门禁(最近一次实测)

- 后端全套件 **305/305 PASS**（2026-12-08，JDK 21、Testcontainers PostgreSQL 16、带 `libx264` 的 FFmpeg，含 6 项 ArchUnit）
- Agent 模块 **60/60 PASS**（2026-12-08，JDK 21）
- 前端 `npm run typecheck && npm run build` **PASS**（2026-12-08，Node.js 22.17.1）
- M5a 端到端验收连续两轮均为 **PASS=91 / FAIL=0**，Tomcat 访问日志中 HTTP 500 为 0。[验收脚本](scripts/acceptance-m5a.sh)
- M4b 整机恢复演练 **PASS=22 / FAIL=0**，SC-6 实测 **RTO 11.425 秒，≤ 12 小时**。[演练报告](docs/recovery-playbook.md#本机实测报告)
- M4a 端到端验收 **PASS=36 / FAIL=0**(`scripts/acceptance-m4.sh`,连跑两轮;设备/令牌/4 文件备份/增量/verify `checked=4`/restore `cmp`/吊销 401)
- M3 在 M5a 启用 FFmpeg 缩略图后复测 **PASS=42 / FAIL=0**，HTTP 500 为 0。2 KiB 占位 MP4 的封面状态为 `SKIPPED`，媒体任务均成功。[验收脚本](scripts/acceptance-m3.sh)
- 时间线性能(SC-3,1000 条):首屏中位 **0.0287s**(M3 验收)与 **0.0217s**(修复后复测),预算 ≤2s
- 已知限制与偶发:见 [docs/progress.md](docs/progress.md) 与 [m3-delivery.md](docs/m3-delivery.md) 的边界章节

## 快速开始(本地开发)

```bash
# 1) 依赖:JDK 21、Maven 3.8+、Node.js 20+、Docker(PostgreSQL 16)
#    注意本机默认 JDK 8 会导致 Maven 失败,请显式设置 JAVA_HOME
export JAVA_HOME=/path/to/jdk-21

# 2) 起数据库(仓库自带 compose 的 db 服务,或任意 PostgreSQL 16)
docker compose -f deploy/docker-compose.yml up -d db

# 3) 后端(默认 :8080;首启会按环境变量创建管理员)
cd backend
mvn -s ../.tools/maven-settings.xml -pl pnas-server -am spring-boot:run
#   或先打包: mvn -pl pnas-server -am package -DskipTests && java -jar pnas-server/target/pnas-server-0.1.0-SNAPSHOT.jar

# 4) 前端(开发态 :5173,代理 /api → :8080)
cd frontend && npm install && npm run dev

# 5) 验收（服务启动时设 PNAS_JOBS_SCHEDULER=true）
#    M5a 服务端需可调用 ffmpeg 和 ffprobe，脚本本机需 python3 和带 libx264 的 ffmpeg
bash scripts/acceptance-m3.sh http://localhost:8080
bash scripts/acceptance-m5a.sh http://127.0.0.1:8080
BASE_URL=http://127.0.0.1:8080 scripts/acceptance-m5b.sh   # 纯 HTTP 隔离实例需设 PNAS_REQUIRE_TLS=false
bash scripts/perf-m3-timeline.sh  http://localhost:8080   # 可选:1000 条时间线首屏

# 6) 备份 Agent(独立模块)
cd agent && /path/to/mvn -s ../.tools/maven-settings.xml package -DskipTests
#   由 Web「备份」页创建设备 → 一次性令牌;或 agent init --server ... --token ... --device ... --root ...
java -cp "target/classes:<jackson 等依赖>" com.pnas.agent.Main backup --once --config ~/.pnas-agent/config.json
bash scripts/acceptance-m4.sh http://localhost:8080        # M4a 端到端验收
```

常用环境变量:`PNAS_DB_URL` / `PNAS_DB_USER` / `PNAS_DB_PASSWORD`、`PNAS_DATA_DIR`(blobs/derived/tmp 根目录)、`PNAS_REQUIRE_TLS`、`PNAS_JOBS_SCHEDULER`、`PNAS_BOOTSTRAP_ADMIN_USERNAME` / `PNAS_BOOTSTRAP_ADMIN_PASSWORD`。

服务端通过 `PNAS_STREAM_FFMPEG_BIN` 和 `PNAS_STREAM_FFPROBE_BIN` 指定程序路径。`PNAS_STREAM_FFMPEG_THUMBNAILS_ENABLED` 默认开启。M5a 验收脚本优先使用 `PNAS_FFMPEG_BIN`，其次探测 `.tools/m5a-ffmpeg/bin/ffmpeg` 和 `PATH` 中的 `ffmpeg`。每轮验收会创建随机成员、目录和媒体库。

本机整机恢复演练在仓库根执行 `bash scripts/restore-drill.sh`。PostgreSQL 容器、端口和报告路径配置见 [恢复手册](docs/recovery-playbook.md#4-本机演练)。

> Maven 直连私有镜像不可达时,使用仓库内的 `.tools/maven-settings.xml`(阿里云公共镜像 + 本地仓库,见 `docs/progress.md`)。

## 文档

| 文档 | 说明 |
|---|---|
| [需求分析](docs/requirements-analysis.md) | v0.3 已确认(M0 + 严谨化评审,2026) |
| [系统架构设计](docs/architecture-design.md) | v0.3 已确认,ADR-01~12 全部通过,与需求 v0.3 同步 |
| [进度记录](docs/progress.md) | 各里程碑结果、验收证据、环境与已知限制 |
| [M6a 设计](docs/superpowers/specs/2026-12-12-m6a-core-workflows-design.md) / [实施计划](docs/superpowers/plans/2026-12-12-m6a-core-workflows.md) | 原目录授权与「共享给我」、文件整理、版本回滚、回收站和空间回收的任务及验收条件 |
| [M2 交付与决策](docs/m2-delivery.md) | M2 证据、裁决与遗留项 |
| [M3 交付与决策](docs/m3-delivery.md) | M3 证据、R1–R32 裁决、已接受边界与 M4/M5 衔接 |
| [M5a 影音设计](docs/superpowers/specs/2026-12-07-m5a-streaming-design.md) / [端到端验收](scripts/acceptance-m5a.sh) | 媒体库、续播、转码、票据和缩略图 |
| [M5b 安全设计](docs/superpowers/specs/2026-12-07-m5b-security-hardening-design.md) / [网络与安全指南](docs/network-and-security.md) | 登录保护、凭证吊销、TLS 部署与 Webhook |
| [M4b 设计 spec](docs/superpowers/specs/2026-12-04-m4b-outbound-backup-design.md) / [恢复手册](docs/recovery-playbook.md) | 出站备份、完整性巡检、站内告警、整机恢复 SOP 与实测报告 |
| [M4a 设计 spec](docs/superpowers/specs/2026-10-24-m4a-backup-agent-design.md) / [实施计划](docs/superpowers/plans/2026-10-24-m4a-backup-agent.md) | M4a 备份 Agent 的设计与 14 任务拆分 |
| [M3 设计 spec](docs/superpowers/specs/2026-09-28-m3-media-design.md) / [实施计划](docs/superpowers/plans/2026-09-28-m3-media.md) | M3 的设计与任务拆分 |
| [M2 实施计划](docs/superpowers/plans/2026-09-07-m2-mvp.md) | M2 的 14 任务计划 |

## 仓库结构

```
backend/    Maven 多模块:pnas-common / pnas-server(单体服务;media 模块含入库/缩略图/时间线)
frontend/   Vue 3 + TypeScript(Vite),Element Plus;生产由 nginx 托管
deploy/     docker-compose、Dockerfile、nginx 配置、env 示例
docs/       需求/架构/进度/交付记录,以及 superpowers 下的 spec 与实施计划
scripts/    acceptance-m2.sh / acceptance-m3.sh / acceptance-m4.sh / acceptance-m5a.sh / acceptance-m5b.sh / restore-drill.sh
agent/      M4a 桌面备份 Agent(独立 Maven 模块:扫描/增量/HTTP/运行器/恢复/打包)
```

## 开发前置要求

- **JDK 21**(本机默认 JDK 8,请通过 sdkman/brew/官方包安装并设置 `JAVA_HOME`);
- Maven 3.8+(随 Maven wrapper 亦可);
- Node.js 20+ 与 npm;
- PostgreSQL 16(推荐 `docker compose up -d db` 起容器)或本机安装;
- Docker 20.10+ / Compose v2(用于一键部署)。

> 注意:后端编译需要 JDK 21;使用 JDK 8 执行 Maven 会失败(`release 21` 不被支持)。
