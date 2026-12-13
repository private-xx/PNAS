# PNAS 进度记录

> 记录每个里程碑的关键结果与断点信息，便于随时恢复。2026-12-14：M6b 本地跨页回归与隔离验收通过，待全分支复核，未合并或上线。

## M4a/M3/M2 技术债收敛（分支 `chore/tech-debt`）

- Manifest 通过递归 SQL 分页读取最新版本及首末块,ACL 批量读取祖先链的权限条目,消除两处 N+1。V5 补齐清单 SHA-256 和未删除节点的父目录索引。
- V6 新建只追加的 `audit_events`,数据库拒绝更新和删除事件,补齐登录、权限、文件、备份和任务操作的审计记录。管理员可在 `/admin/audit` 按动作筛选并翻页。审计 API 在安全过滤链和控制器校验管理员权限,空白动作视为未筛选,事件时间对齐 PostgreSQL 微秒精度。
- 禁用账号通过密码校验后返回 403,保留登录失败计数,阻止创建会话,并追加 `AUTH_LOGIN_FAILED`（`ACCOUNT_DISABLED`）。
- 无 EXIF 拍摄时间时,媒体入库优先使用 `file_versions.source_mtime`,缺失时使用版本创建时间,均标记为 `MTIME`。
- `FilesService` 拒绝以文件作为目录列出子项,禁止将根目录移入回收站。同名恢复按 `(restored)`、`(restored 2)` 等顺序查找可用名称,审计记录最终名称。
- 2026-12-04 全量回归通过。后端 **177/177 PASS**（PostgreSQL 16,含 5 项 ArchUnit）,Agent **60/60 PASS**,前端在 Node.js **22.17.1** 上运行 `npm run build` 通过（vue-tsc + Vite）。

## 总体状态

| 里程碑 | 内容 | 状态 |
|---|---|---|
| M0 | 需求分析 | ✅ [requirements-analysis.md](requirements-analysis.md) v0.3 已确认(M0 + 严谨化评审 M0-R2,2026) |
| M1 | 架构设计 | ✅ [architecture-design.md](architecture-design.md) v0.3,ADR-01~12 全部确认,与需求 v0.3 同步 |
| M2 | MVP 实现 | ✅ **已合并进 `main`**(PR #1,合并提交 `dc5afe5`):14 任务全部实现并逐任务评审 + 三段最终评审;后端全套件 **47/47**、前端构建通过、端到端验收 **PASS=23/FAIL=0**;交付与决策记录见 [m2-delivery.md](m2-delivery.md) |
| M3 | 媒体(时间线 / 日期相册 / 缩略图 / 视频播放) | ✅ **已合并进 `main`**(PR #2,合并提交 `3b12e96`):13 个任务实现完成;后端全套件 **126/126**、前端构建 PASS;验收 **PASS=42 / FAIL=0**;SC-3 时间线首屏 1000 条实测中位数 **0.0287s / 修复后复测 0.0217s**(预算 ≤2s);交付与决策见 [m3-delivery.md](m3-delivery.md) |
| M4 | 备份(桌面 Agent) | ✅ **M4a 已合并进 `main`**(PR #3,合并提交 `bcbc4c9`)。里程碑验收 **PASS=36/FAIL=0**,macOS app-image 打包通过。Windows 打包与其余备份范围见下文。 |
| M4b | NAS 出站备份、完整性巡检、站内告警、整机恢复 | ✅ `m4b-outbound-backup` 已交付。恢复演练 **PASS=22 / FAIL=0**，见 [恢复手册及报告](recovery-playbook.md)。 |
| M5a | 媒体库、影音流媒体与扩展缩略图 | ✅ `m5a-streaming` 已交付。[设计](superpowers/specs/2026-12-07-m5a-streaming-design.md) · [验收脚本](../scripts/acceptance-m5a.sh) |
| M5b | 安全加固、外网访问与通知 | ✅ 已合并至 `main`（`a803a73`）。R31 已收敛关闭。[接入指南](network-and-security.md) · [验收脚本](../scripts/acceptance-m5b.sh) |
| M6a | 目录共享、文件操作与安全回收 | 任务已通过，尚未合并。[隔离验收、复验和未验范围](m6a-delivery.md) |
| M6b | 前端重设计、九页跨页回归 | 本地验收通过，待全分支复核。[分层证据、复验和未验范围](m6b-delivery.md) |
| M6 整体验收 | 两周试运行与文档 | 尚未开始，M6a、M6b 均不计入连续试运行天数。 |
| M7 | 后续立项(镜像同步、移动通道评估等 Could 项) | 待启动 |

## M6b 前端重设计（2026-12-13 至 2026-12-14）

- `m6b-apple-ui` 从 `ad828c8` 开发。登录、文件、照片与灯箱按本地原型对照，其他路由沿用同一框架，保留原 API 和权限边界。
- T13：前端 108/108，类型检查、构建通过。离线桩 12 个脚本通过，九页双主题主矩阵 90 格、四个断点 72 格通过。独立运行 `bash scripts/test-m6a-isolation.sh && bash scripts/restore-drill.sh --m6b` 退出 0；临时服务验证了撤权、续传、回滚恢复、照片分页、MP4 解码续播、设备与会话、试算任务及审计翻页，资源清理通过。
- `22908e5` 后复验：桩矩阵每格遇到已记录的拦截异常即停止，仍核对迟到错误。真实服务从冷启到翻页未取原件，灯箱只取当前资产一次，200 响应与样本逐字节一致，JPEG 解码为 960×540。
- 共享 5 Mbps 响应体预算下首页 19 次 / 1,671,119 B、照片 45 次 / 1,737,626 B，照片首批缩略图从 60/60 降到 30/60。样本尺寸已变，不直接比较字节收益，也不是公网测速。全量构建较分支前增加 149,987 B，逐文件 gzip 增加 49,840 B。分层统计、未验项和复验命令见 [M6b 交付记录](m6b-delivery.md)。下一步由协调者复核全分支。

## M6a 设计与实施计划（2026-12-12 至 2026-12-13）

- 基线：`main@a803a73`，工作分支 `m6a-core-workflows`。直接授权现有目录，接收者通过「共享给我」进入，不开放私人上级目录，不复制数据。
- T1：[设计规格](superpowers/specs/2026-12-12-m6a-core-workflows-design.md)已确认，包含共享写入的归属、历史版本的可见范围，以及永久删除和物理回收的保护条件。
- [T2–T9 实施计划](superpowers/plans/2026-12-12-m6a-core-workflows.md)中的 16 个任务均已实现并通过逐项独立评审，90 个步骤已勾选。
- T2.1 `2c7276b`：支持修改显示名与角色，变更角色才吊销原凭证；角色和启停共用管理员保护。独立评审通过，管理员、组、登录与设备定向 29/29。
- T2.2 `654155d`：历史混合属主子树按实际权限比较，拒绝退组、删组或修改 ACL 导致的间接扩权。独立评审通过，定向 34/34，后端全量 318/318（含 6 项 ArchUnit）。未改动旧属主；大规模历史子树的锁持有时间尚未压测。
- T3.1 `ec16264`、T3.2 `23d82ca` / `edc0811`：实现「共享给我」、条件授权、共享写入归属及自动备份区只读上限。评审发现的历史备份子树退组误报已修复，相关 53 项通过。
- T3.3 `4400612`：上传完成重试绑定原节点和版本，新增 V12 记录及提交后扫描。定向 41/41；T3 独立评审通过，后端全量 352/352，零跳过。共享大目录查询次数仍需观察。
- T4（`4c3afdd`、`930648e`）：单项移动保留身份和历史，递归复制只取当前版本。修复历史非法子项名可被复制的问题，整树失败无部分结果；含备份清单、移动后撤权重试在内，定向 37/37。
- T5.1（`d6c3d05`）：历史下载限属主或管理员，下载长度和正文绑定同一版本，回滚追加版本。验证跨块 Range、空文件、双回滚与并发上传，定向 34/34。
- T5.2（`8cf384b`）：先过滤旧媒体索引再分页聚合，缩略图和正文限定当前版，播放每次复核授权。定向 42/42，补充 46/46；T4–T5 后端全量 380/380（含 ArchUnit 6 项），无跳过。
- T6.1（`4310097`、`0f272d0`）：仅展示本人最外层可恢复项，保留独立删除标记和 ACL；连续重名恢复后人工条目 ID、标题、简介和海报哈希保持不变。恢复审计仅记必要标识，不再保存文件名。复验 130/130。
- T6.2（`f346f9a`、`55fc1be`）：提供按批次永久删除、过期预览和默认关闭的自动清除。每树复核策略和占用，叶到根清除元数据，不删物理文件。重试和取消在行锁下重读，执行中的维护任务不可取消。定向 48/48。
- T6 全量首次遇到测试库空闲连接预占和跨时钟断言问题，已仅修订测试夹具（`e361965`）。修复及独立复评后后端 412/412（含 ArchUnit 6 项），无跳过。
- T7.1（`1300ef4`、`9e55bf1`）：读写、派生生成和出站快照持锁至实际使用结束，移除旧 HLS 定时实删。断连时不复用失效会话，阻止本机排他；分片首读复核身份。定向 69/69。
- T7.2（`5721a89`、`3e4995b`、`ef26c5d`、`85add89`）：预览不实删，重新引用撤候选，间隔至少 24 小时后另轮复查。V15 要求离线绑定源卷，按项复核锁与目录句柄；中断重试保留已提交累计。首轮全量发现旧用例复用已成功任务，已改为按生产规则重新入队。两轮复评后后端 465/465（含 ArchUnit 6 项），无跳过。
- 边界：仅在隔离测试库、临时根与独立目标做清除测试。Darwin arm64 已测；Linux 安全目录流仅静态复核，未改变真实挂载验证。数据库与文件删除不具备跨系统原子性，不估算未提交批次释放量。
- T8.1（`93eb4c5`、`80d7bea`）：空根上传、共享导航和带 If-Match 的授权编辑；同目录不同共享入口的迟到响应互不干扰。前端测试 22/22。
- T8.2（`3e1363d`、`2cdd738`、`1211866`）：移动复制、逐项取消和失败反馈、条件回滚及删除批次确认。目标浏览发现当前源路径失权时清空源视图；仅同名冲突提示改名。前端测试 35/35。
- T8.3（`df7da9e`、`528262c`）：成员与组管理、保留期试算、两项实删独立启用和任务计数展示。前端测试 43/43、类型检查和构建通过。复跑 1440×960 与 390×844 离线 Chrome 交互（构建产物 + 桩 API），普通成员、管理员、键盘与触控通过，真实后端集成单独验收。
- T9 逐项评审阶段（`5726d36`、`3142041`、`e9b3b22`、`8823104`）：离线隔离检查 4 组及清理测试 12 项通过。复核本轮进程组、源目录身份及嵌套挂载，M4 使用本轮 Agent 包。后端全量曾有 1 项登录限流时间断言失败，同轮库计数与锁定时长正确，未确定失败瞬间的时差。新环境复验后端 465/465（含 ArchUnit 6）、Agent 60/60、前端 43/43，零跳过，类型和构建通过。
- 整分支审查前的 `bash scripts/acceptance-m6a.sh --regression` 复验 385/385：M6a 37、M2 23、M3 42、M4a 36、M5a 91、M5b 128、恢复 28 项均零失败。M5b 仅回环 HTTP，未覆盖 TLS、301、同库重启和真实 Webhook 四组可选场景。恢复前清旧候选、绑定与遗留任务，V15 离线重绑，停调度首启，复验先跑两项新预览，小样本 RTO 22.028 秒。见[交付记录](m6a-delivery.md)与[恢复手册](recovery-playbook.md)。

### M6a 整分支复核（2026-12-13）

- `b84952c`、`96b9f9f`、`0d1e280`、`63cc1b7`、`7474db5`：恢复前隔离未提交上传，核验去重和版本清单；固定下载授权和选版快照，存储策略使用强 ETag 条件写；按用户与内容隔离续传；维护任务在每树操作时复核执行资格，领取时重读进度。
- `4fdb9a3`、`7806079`、`fa5947a`：批量执行时不丢反馈，保留移出文件的原提交结果，并发测试不依赖摘要完成顺序。独立复评确认原 9 项问题已处理，另指出满载队列可能重复创建版本。`aeb9c0f` 已修复并复验，未再作独立评审。
- 最终全量：后端 477/477（含 ArchUnit 6）、Agent 60/60、前端 50/50，类型及构建通过。隔离脚本 4 组和清理 12/12；桌面与手机宽度的桩接口交互复验通过。真实回归 394/394（M6a 41、M2 23、M3 42、M4a 36、M5a 91、M5b 128、恢复 33），5 块样本 RTO 25.035 秒。M5b 四组选配仍未执行。未合并、未发布、未开始两周试运行。详见[交付记录](m6a-delivery.md)。

## M5b 完成情况（2026-12-08）

| 任务 | 交付 |
|---|---|
| M5b-T1 | V10 迁移、PostgreSQL 账号及 IP 登录退避、会话元数据和个人会话 API、管理员启停账号及凭证吊销。 |
| M5b-T2 | API 安全响应头、Nginx HTTPS 和 HTTP 跳转、Compose TLS 覆盖、自签证书脚本，以及时间线 ACL 收敛。 |
| M5b-T3 | Webhook 管理 API、配置与脱敏回显、私网及环回地址校验、HMAC-SHA256 签名和异步通知。 |
| M5b-T4 | Web 安全页、个人会话和管理员用户管理、Webhook 设置与测试发送、网络与安全接入指南。 |
| M5b-T5 | 端到端验收脚本、真实 TLS 和 Webhook 实跑、三套件全量门禁，以及未登录进入安全页后的导航回归修复。 |

| 出口 | 实测结果 |
|---|---|
| E1 登录与凭证 | 前五次错密为 401，第六次用正确密码仍为 429。确认 USER/IP 计数已落入 PostgreSQL，更换 Java 进程并连接同一库后仍返回 429。个人会话归属、跨用户吊销 404、管理员权限 403、禁用后原 Cookie 与 PAT 立即 401、启用后重新登录、管理员强制下线均通过。 |
| E2 入口安全 | 本机 Nginx 用自签证书提供真实 TLS。HTTP 入口 301，SPA 及 API 200/401 带安全响应头，TLS 响应含 HSTS，登录会话 Cookie 带 Secure、HttpOnly、SameSite，纯 HTTP API 无 HSTS。另从同一 TLS 入口复跑 M5a，验证视频 Range 206、多码率 HLS 和播放票据。 |
| E3 Webhook | 默认配置拒绝环回 IP 与解析到环回地址的主机名。允许私有地址的隔离实例中，配置回显和审计均隐藏密钥。接收端用原始请求体验证测试事件与管理员设备备份失败告警的 HMAC-SHA256，投递端拒绝跟随 302。接收端返回 500 时，测试 API 仍返回 200 并报告上游状态，备份失败记录与站内告警正常提交。 |
| E4 R31 | 三张 JPEG 完成扫描和缩略图。用户授权与组授权下，允许目录的详情、列表及月桶可见，显式 DENY 与继承截断目录的详情为 404、列表及各自月桶均不可见。**M3 遗留 R31 已在 M5b 收敛关闭。** |
| E5 页面与审计 | 通过 TLS 入口使用真实浏览器验证管理员和成员的安全页，覆盖个人会话吊销、管理员禁用和恢复成员、Webhook 设置及权限隔离。此轮修复匿名会话探测抢先导航导致登录后丢失安全页目标的问题，新增前端回归用例。审计核实会话吊销、用户状态、Webhook 配置与测试事件。 |

验收使用最新后端 JAR、Node.js 22.17.1 构建的前端及 `pnas-acc-db:55432` 上的两套独立临时库。Tomcat 工作目录、访问日志、FFmpeg 媒体数据、证书及 Webhook 接收端均使用隔离目录或端口。

| 实测 | M5b 脚本 | Tomcat 访问记录 | HTTP 500 |
|---|---|---:|---:|
| A · TLS、默认 SSRF 防护、重启锁定 | **PASS=143 / FAIL=0** | 187（M5b 阶段含健康检查共 87 条，其余来自浏览器验收及 M5a 复测） | 0 |
| B · Webhook HMAC、异步告警、故障隔离 | **PASS=167 / FAIL=0** | 97 | 0 |

- 同一 TLS 入口的 M5a 视频复测为 **PASS=91 / FAIL=0**。两轮服务端日志均无未处理异常。结束后停止临时 Java、Nginx、Python 接收端及浏览器，确认端口无监听，删除临时库及目录。
- 全量门禁通过。后端 **305/305 PASS**，包含 6 项 ArchUnit、M5a FFmpeg 和全部 M5b 测试。Agent **60/60 PASS**。前端 Node.js **22.17.1** 上 `node --test` **1/1 PASS**，`npm run typecheck && npm run build` 通过。三套件均为 0 失败、0 错误、0 跳过。
- 验收脚本使用 `curl` 和 `python3`。TLS 入口通过 `BASE_URL` 和 `CURL_INSECURE=1` 指定，可传入 `HTTP_REDIRECT_URL` 及 `BACKEND_RESTART_SCRIPT`。私网回调轮在隔离实例开启 `PNAS_NOTIFY_WEBHOOK_ALLOW_PRIVATE_ADDRESSES=true`，设置 `WEBHOOK_RECEIVER_URL=http://127.0.0.1:<空闲端口>/ok` 即可启动脚本内置接收端。

[M5b 设计规格](superpowers/specs/2026-12-07-m5b-security-hardening-design.md) · [接入指南](network-and-security.md) · [验收脚本](../scripts/acceptance-m5b.sh)

## M5a 完成情况（2026-12-07）

- V9 新增媒体库、条目、续播进度和转码状态。媒体库支持电影、剧集和照片，按文件名识别标题、年份和季集，重扫保留人工元数据和海报。影院页提供海报墙、标题搜索、管理员编辑和直放/HLS 播放器。库和条目的可见性沿用节点 ACL，进度按用户与节点保存。[M5a 设计](superpowers/specs/2026-12-07-m5a-streaming-design.md)
- 兼容视频可按 Range 直放，其余视频按需转码为 H.264/AAC HLS，根据源尺寸选择 720p 和 480p。播放票据限时、绑定用户与节点，读取清单和分片时重新校验 ACL。时间线复用 256/512 JPEG 缓存，支持视频首秒封面和 WebP、HEIC/HEIF、AVIF 缩略图。无法解码的文件标记为 `SKIPPED`。
- 脚本使用 FFmpeg 生成两个 2 秒样本和 JPEG 海报，覆盖 E1/E2/E3/E5/E6。验收检查刮削、条件读取、ACL 与续播隔离、Range 206、两档 HLS、分片、票据及视频封面。撤销成员目录读权限后，原票据实测立即返回 404。[M5a 验收脚本](../scripts/acceptance-m5a.sh)
- 最新 JAR 在 `pnas-acc-db` 的独立临时库和 `127.0.0.1:8097` 实跑。启用了任务调度、FFmpeg 缩略图和 Tomcat 访问日志，使用带 `libx264` 的本机 FFmpeg。M5a 使用自动探测和 `PNAS_FFMPEG_BIN` 覆盖连续两轮，均为 **PASS=91 / FAIL=0**。同一实例运行 M3 得到 **PASS=42 / FAIL=0**。三轮访问日志分别为 78、77 和 59 条，HTTP 500 和服务端错误均为 0。
- M3 的 2 KiB 占位 MP4 封面状态为 `SKIPPED`。数据库记录显示上传和重建共执行 2 个成功的 `media.scan` 与 4 个成功跳过的 `media.thumb`，失败和重试均为 0。验收结束后关闭 Java 进程，删除临时库和包含 Tomcat 工作目录的临时目录。[M3 验收脚本](../scripts/acceptance-m3.sh)
- 全量门禁在 JDK 21 下通过，后端 **243/243 PASS**（含 6 项 ArchUnit），Agent **60/60 PASS**，两套件失败、错误和跳过均为 0。前端在 Node.js 22.17.1 上通过 `npm run typecheck && npm run build`。
- 后端全量使用 `mvn -o -s ../.tools/maven-settings.xml -Dpnas.stream.ffmpeg-bin=/path/to/ffmpeg test`。将同一个带 `libx264` 的 FFmpeg 所在目录放在 `PATH` 首位，供直接调用 `ffmpeg` 的测试和样本生成器使用。

## M4b 完成情况（2026-12-04）

- 交付 V7 迁移、通知 API 与 Web 通知中心、管理员备份和巡检面板。NAS 出站备份将一致性 PostgreSQL 快照与引用块写到 `LOCAL_DIR` 目标，支持手动与定时运行、块复用、按份轮换和目标端块回收。巡检按 SHA-256 定位缺失或损坏，站内告警覆盖 Agent 失败、出站失败、巡检异常和磁盘空间不足。[M4b 设计](superpowers/specs/2026-12-04-m4b-outbound-backup-design.md)
- E1–E4 集成测试覆盖手动和定时出站、保留快照共享块、损坏和缺失块定位、四类告警的收件人与冷却去重，以及通知隔离、分页和幂等已读。
- E5 与 SC-6 用 `bash scripts/restore-drill.sh` 实测。快照 `2026-12-04T07-57-39.187Z_b53d7348` 共 5 个块，数据库压缩包 8,341 字节。源实例关停后，在空库和空目录恢复并重新启动，验证两账号登录、私有文件访问隔离、三个当前文件和一个历史版本的 SHA-256、审计触发器、巡检和 JPEG 缩略图重建。**RTO 11.425 秒，≤ 12 小时**。[本机实测报告](recovery-playbook.md#本机实测报告)
- 演练发现数据库中的 `READY` 缩略图状态会随备份恢复，媒体重建现会检查两个尺寸的缓存文件并补建缺失缩略图。回归用例以 `READY` 记录和空派生目录复现。
- 最终回归（JDK 21、Node.js 22.17.1）。后端 **215/215 PASS**，Agent **60/60 PASS**，两套件失败、错误、跳过均为 0。前端 `npm run typecheck && npm run build` 通过。

### 合并后专项加固（2026-12-04）

- 文件与视频流式下载在初始请求完成认证和 ACL 校验后，允许 Tomcat 内部 `DispatcherType.ASYNC` 收尾分派，修复响应提交后再次鉴权导致的服务端异常。真实端口回归逐次验证 20 次全量及 Range 下载的状态、字节与异步收尾，并覆盖未登录 401 和跨用户拒绝。
- `pg_dump` 看门狗覆盖标准输出、标准错误读取及进程退出等待。`PNAS_BACKUP_PG_DUMP_TIMEOUT_SECONDS` 默认 1800 秒，超时终止进程并清理未完成的压缩文件。
- Compose 补充出站备份独立宿主机目录挂载示例及生产 TLS、`PNAS_REQUIRE_TLS=true` 提示，`docker compose -f deploy/docker-compose.yml config` 校验通过。
- 恢复演练将源和恢复实例的 Tomcat 工作目录置于演练临时目录。复测 **PASS=22 / FAIL=0**，RTO **12.342 秒**，`/tmp` 与系统临时目录均无本轮新增的 `tomcat.*` 残留。
- 后端全量 **218/218 PASS**。新 JAR 在隔离库和 `127.0.0.1:8096` 完成 M3 验收 **PASS=42 / FAIL=0**。服务端日志中 `AccessDeniedException` 与 `response is already committed` 各 0 条，Tomcat 访问日志 42 条，其中下载 `206` 两条、HTTP `500` 零条。

## M4a 完成情况(2026-11-03)

- 范围:备份域后端(设备/令牌/运行记录/清单/上传携带 sourceMtime)、桌面 Agent(配置/扫描/增量/HTTP 客户端/备份/恢复/校验/实时监视/定时/失败重试/init·status 命令行)、Web 备份页;以及 macOS/Windows 打包、E2E 验收脚本与本文档。
- 执行计划与账本:`.superpowers/sdd/2026-10-24-m4a-backup-agent/`(T1–T14;本文件即 T14 文档产出)。
- **提交链**(`m4a-backup`,基于 `main`):`dc56c4b`(计划/插件锁定)→ `4d00e3e`/`17e9713`/`990b135`/`999be18`(设备、Bearer 令牌、运行记录)→ `c3ac80b`(清单)→ `4b277d7`…`3dad9bc`(Agent 骨架、扫描/增量、HTTP、运行器、监视/定时、恢复/校验)→ `cf1f9b9`(前端备份页)→ `191c5db`(恢复路径安全);截至 `b415991` 共 **26** 个实现/修复提交(`git log --oneline main..HEAD | wc -l` 实测),最终整分支评审修复提交紧随其后。
- **质量门禁**:
  - 后端全套件(HEAD `191c5db`,`mvn -o -s ../.tools/maven-settings.xml -pl pnas-server -am test`):**`Tests run: 156, Failures: 0, Errors: 0, Skipped: 0`**,BUILD SUCCESS(M3 为 126;M4a 新增 30 项)。
  - Agent 模块(`cd agent && mvn -o -s ../.tools/maven-settings.xml test`):**`Tests run: 60, Failures: 0, Errors: 0, Skipped: 0`**(9 个测试类;M4a 基线 52,最终修复新增 8)。
- **最终整分支评审修复(2026-11-03,`b415991` 之后)**:
  - **重试实装**(此前 `maxRetries`/`retryBackoffMs` 是死配置):`HttpJson.withRetry(maxRetries, backoffMs)` 提供统一重试;`UploadClient.putChunk`/`complete` 最多重试 `maxRetries` 次(总尝试 1+N),指数退避 `retryBackoffMs, 2x, 4x…`,仅重试 `IOException` 与 5xx/429,401/403/409 等 4xx 绝不重试;`ManifestClient.all` 以整轮翻页为重试单元(IOException/5xx 时从第一页重拉),避免半份清单造成误判。`Main` 将配置值接入 `HttpJson`,配置真正生效。
  - **`init`/`status` 不再是静默 no-op**:`init --server --token --device --root [--root …] [--config]` 生成配置(intervalMinutes=360、realtime=true、exclude=[]、maxRetries=3、retryBackoffMs=500)并打印写入路径;`status` 打印 serverUrl/deviceId/roots/interval/realtime,并查询 `GET /api/v1/backup/runs?limit=1` 展示最近运行(id/mode/status/startedAt),无记录时输出“暂无运行记录”。
  - **健壮性**:`Runner` 分块读取改为短读补齐(循环读到满块或 EOF),避免 undersized chunk 导致首末块哈希与服务端不一致;`Scanner.normalizeRemoteName` 丢弃前导 `/`、空段与 `.`/`..` 段,防止远端路径逃逸。
  - **`verify` 默认全量扫描**:实现默认 `limit=0` 即全量(规格曾写“抽样 20”),这是有意偏离——校验以完整性优先,抽样会漏报损坏文件;需要抽样时仍可用 `--limit N`。
  - **打包限制不变**:Windows 打包/安装/任务计划仍未实测,macOS `.dmg` 仍受本机沙箱 `hdiutil` 限制,与下文一致。
- **E2E 验收**:`scripts/acceptance-m4.sh`(幂等;`BASE` 参数,默认 `http://localhost:8080`;无 jq 依赖,python3 解析 JSON)。隔离环境:PostgreSQL 容器 `pnas-acc-db`(库 `pnas`,已含 V1–V4)、server `:8092`、`PNAS_DATA_DIR=/tmp/pnas-m4a-e2e`、`PNAS_REQUIRE_TLS=false`;同一构建连续两次 **PASS=36 / FAIL=0**。覆盖:
  - admin 登录 HTTP 200 + CSRF 头;创建设备 HTTP 200 并返回设备 ID/令牌;
  - 4 个源文件(含 5,000,000 字节大文件)首次备份退出码 0、`uploaded=4`;服务端节点树 `/自动备份/<deviceId>/Files/` 经 API 断言 4 个条目齐备(`a.txt`、`b.txt`、`big.bin`、`sub`)、`sub` 目录存在、`big.bin` 大小 = 5,000,000;`b.txt`/`big.bin`/`sub/c.txt` 的内容由后续 `verify --all` 下载并比对清单哈希覆盖(`sub/c.txt` 未单独走节点 API);
  - 修改 `a.txt` 后二次备份退出码 0、`uploaded=1 skipped=3`、`a.txt` 最新版本 = 2(验证文件级增量);
  - `verify --all` 退出码 0,脚本断言输出含 `checked=4 passed=4 failed=0`(打印该行);`restore --path Files/a.txt` 退出码 0 且 `cmp` 与源文件一致;
  - 吊销设备 HTTP 204;随后备份返回 HTTP 401、agent 退出码 2。
  - 环境备注:本机 `:8081` 被 2026-09-11 启动的旧 `pnas_fresh` 服务占用、`:8082` 有 node 进程监听 `[::1]`,故验收服务起在 `:8092`;未触碰 `:8080` 的既有服务。
- **打包**:
  - macOS:`agent/packaging/package-macos.sh`(jpackage + 手工 bundle,Jackson 三 jar 放入 `bundle/lib` 并写入 jar 清单 `Class-Path`)。本机 `jpackage --type dmg` 在 hdiutil 阶段失败,精确报错为 **`hdiutil: create failed - 操作不被允许`**(受限沙箱下 hdiutil 的 disk image 设备操作被拒绝,直接调用 `hdiutil create` 同样复现,非脚本逻辑错误);改用 `--type app-image` 成功生成 `agent/target/package/PNAS Agent.app`,并用该 app 对 `:8092` 实跑 `backup --once` → `seen=1 uploaded=1 failed=0`、退出码 0,证明 Jackson 依赖与入口随包可用。`.dmg` 需在非沙箱 macOS 终端复跑脚本确认。
  - Windows:`agent/packaging/windows.md`(构建命令 + jpackage + Task Scheduler 注册 + 限制),**未实测**;与 macOS 相同,`--app-version` 固定为 `1.0.0`(jpackage 不允许首段为 0,项目版本 `0.1.0-SNAPSHOT` 不能直接使用)。
- M4a 遗留的备份清单 N+1 和备份操作审计缺口已在本轮技术债收敛中消除。
- **已知限制与延后项(M4a 接受)**:
  - Windows Agent 的打包、安装与任务计划未实测(当前仅文档);
  - 增量是**文件级**(大小/mtime/首末块哈希),块级 delta 延后;大文件小改动会整文件重传;
  - 设备令牌仅以哈希落库(创建时一次性返回),丢失需重建;吊销即时生效(验收已覆盖)。

## M3 完成情况(2026-10-22)

- 范围:媒体元数据入库(EXIF/MP4 时长)、缩略图(256/512)、时间线(游标分页 + 可见性 CTE)、日期桶/日期相册、单条读取 ACL、视频 Range 复用、回收站排除与重建索引;前端时间线/相册/查看器/播放/任务中心。
- 执行计划与账本:`.superpowers/sdd/2026-09-28-m3-media/`(T1–T13;本文件即 T13 的文档产出)。
- **质量门禁**:后端全套件 **126/126 PASS**(含 M2 的 47;M3 新增 79 项;最终集成态在 HEAD `412e77d` 上实测,修复波评审基线 124/124);前端 `npm run build`(vue-tsc 类型检查 + vite 打包)**PASS**。
- **验收**:修复轮在隔离环境(全新数据库 `pnas_m3_fixwave` + `--server.port=8091`)连续两次运行 `bash scripts/acceptance-m3.sh http://localhost:8091`,均 **PASS=42 / FAIL=0**;此前的 8090 环境为 PASS=31 / FAIL=0(本轮脚本新增 11 项断言,见下)。脚本幂等;时间线与跨用户隔离断言只针对本轮上传的 4 个节点,年/月桶与日期相册按当年全局口径断言。覆盖:
  - 健康检查;admin 登录 + 随机成员创建/登录(CSRF 取自登录响应头);
  - 3 张内容互不相同的真实 JPEG(JDK ImageIO 生成,不同渐变参数,避免 `IIOException: Huffman table`)+ 1 个 MP4 分块上传;
  - `media.scan`/`media.thumb` 队列 60s 内排空且本轮无 FAILED/DEAD;
  - 时间线含本次 4 项;`/media/assets/{id}/thumb?size=256` → 200 + `image/jpeg`;当年月桶合计 ≥4 **且本月桶 ≥4**(均为当年全局口径);`/media/albums/dates` 非空(全局口径)。时间线读取先断言 HTTP 200,再用 python3 解析 JSON(不对可能为错误体的响应做 `grep -c`);
  - 跨用户隔离:成员读管理员缩略图 404、成员时间线 HTTP 200 且解析后不含该资产;
  - 视频 `/media/assets/{id}/content` + `Range: bytes=0-15` → 206 且 `Content-Range: bytes 0-15/`;
  - 删除 → 时间线消失(HTTP 200 + JSON 计数 0)→ 恢复 → 重新出现(HTTP 200 + JSON 计数 1);`POST /media/reindex` → 202,等待完成后条目数不变,且资产详情 `GET /media/assets/{id}` 仍为 200、时间线仍含该节点(非恒真信号)。
- **性能(SC-3,1000 张首屏 ≤2s)**:`bash scripts/perf-m3-timeline.sh <BASE>`(首次 T13 于 `:8090`;修复波在隔离库/`:8091` 复测)。口径:psql 直插 1000 条 `media_assets`(绕开上传),`taken_at` 从 `now()` 起按 8h 间隔向过去铺开(1000 条约 11 个月,脚本按实际 min/max 计算跨度)、`thumb_status='READY'`、`indexed_at=now()`,全部复用同一已入库版本的 `manifest_sha256/size_bytes`(blob 与缩略图各一份),只测查询 + 首屏 JSON;端点 `GET /api/v1/media/timeline?limit=60`,3 次预热 + 5 次计时,每次断言 HTTP 200 后取 `curl time_total` 中位数。
  - 实测(T13):`[0.029968, 0.029064, 0.027618, 0.028661, 0.027169]s`(N=1000,返回 60 条),**中位数 0.0287s**;**修复波复测**:同样 N=1000,5 次计时**中位数 0.0217s**(`PNAS_PERF_KEEP=1` 复跑 0.0172s、清理后 0.0179s),均判定 ✅ ≤2s(本机单实例、PostgreSQL 16 容器、库与数据盘同机;正式部署需按其硬件复测)。
- **环境复现**:Postgres 容器 `pnas-acc-db`(host 55432,`acc/acc`,`pnas_m3`);`PNAS_JOBS_SCHEDULER=true`(否则媒体任务不会被领取);服务 `--server.port=8090`;Java 21 与 Maven 见下方工具链。
- **已知限制与延后项(M3 接受,M5 收敛)**:
  - M3 的 HEIC/HEIF、WebP、AVIF 可入库，缩略图状态为 `SKIPPED`。M5a 已加入 FFmpeg 解码回退和 256/512 JPEG 缩略图。
  - M3 视频使用 Range 直放，缩略图请求返回 404。M5a 已加入视频首秒封面及 256/512 JPEG 缩略图。
  - M3 交付时，时间线可见性按"可读根 + 子树"近似，部分后代的 ACL 会出现"列表可见、单条打开 404"。已在 M5b 收敛关闭（R31）。
  - 月桶/日期相册按 PostgreSQL 会话时区分组(与 EXIF 无时区字段按本地墙上时间解释一致),跨时区部署会整体偏移;
  - 重建索引按"每节点一个 media.scan"排队,调度器 5s/20 条,超大库重建耗时线性增长(性能脚本默认在测完后清理直插数据,以便验收脚本可重复运行);
  - **日期相册的月份只做静态展示,无月份筛选/跳转**(年/月跳转明确延后至 M5,`api/media.ts#listBuckets` 仅保留为 `reserved: 年/月跳转(M5)` 的接口);
  - **验收脚本的桶断言覆盖单月分布**:本轮 4 项落在同一个月,断言"合计 ≥4 且本月桶 ≥4";跨月拆分由服务层单测覆盖;
  - **验收脚本的 "MP4" 为 2 KiB 占位字节**,只验证上传/Range/可达链路,真实 MP4 时长解析由单元/集成测试覆盖;
  - **SC-3 性能为单机单次绝对值**(3 次预热 + 5 次中位数,非并发/多实例基准),正式部署需按目标硬件复测。
  - 原「MockMvc 异步流式偶发竞态」记录涉及的真实 Tomcat 异步收尾鉴权异常，已由放行 `DispatcherType.ASYNC` 根治。真实端口回归覆盖完整及 Range 下载的内容和异步分派异常。MockMvc 测试桩的响应头并发写入仍由原有限重试处理。

## M2 完成情况(2026-09-11)

- 执行计划:`docs/superpowers/plans/2026-09-07-m2-mvp.md`(14 任务,TDD 化;subagent 驱动执行)
- SDD 账本(含全部裁决 R1–R18 与 deferred minors):`.superpowers/sdd/2026-09-07-m2-mvp/progress.md`(gitignore)
- 提交链(m2-mvp):`7962214 → 6765c94(T1) → 2a94dfd(T2) → 05448b8+7df53af(T3) → 6340811(T5) → cf48ad0+c1022cd+16556f9(T6) → a9723e1+1f5ef02(T4) → 1a23449(T7) → 1a72da5(T8) → 7bb4469(T9) → ac86672(前端 T10–12) → 4ed6f17(修复轮) → e02b0cb(验收脚本幂等化) → b3f9609(preview 同源网关)`
- 验收证据:`scripts/acceptance-m2.sh` → **PASS=21 / FAIL=0**(两用户隔离、4 MiB 分块上传与哈希一致、断点续传、Range 206/416、删除→回收站→恢复);同源网关路径(SPA 托管 + `/api` 反代 + CSRF)已验证;生产 nginx 配置见 `deploy/nginx/default.conf`(运行时验证因镜像源不可用而改用等价方案,见账本)
- 已推送到 GitHub:`main`(文档+骨架基线)与 `m2-mvp`(全部实现提交)
- 环境:JAVA_HOME=`.tools/jdk-21.0.12.1+1/Contents/Home`;Maven 需 `-s ../.tools/maven-settings.xml`;Docker 已运行(postgres/ryuk 镜像本地)

## 已完成(截至本次断点)

1. **M0 需求分析**——用户场景(家庭小团队 2–8 人、纯软件不绑硬件)、范围、MoSCoW 优先级、里程碑、决策记录 D1~D9 落档(v0.1/v0.2)。
2. **M0-R2 需求严谨化评审(2026)**——基于 superpowers 方法论重审需求,产出 v0.3:
   - 新增决策 **D10**(手机照片经 Web 批量上传,桌面为自动通道)、**D11**(at-rest 加密由部署层磁盘/卷加密承担)、**D12**(默认仅管理员建用户,注册开关默认关);
   - 修复 B1–B10 一致性残留(标题"多端同步"、幽灵"访客角色"、M1 状态过时、Q/D 双表冗余等);
   - 成功标准改为**可测口径表 SC-1~6**(含验证方式与 FR/NFR 追踪);绝对吞吐目标改相对基线;
   - 决策记录合并为单一真源(§8)。
3. **M1 架构设计**——模块化单体 + PostgreSQL16 + nginx 托管前端;4MiB 分块 sha256 内容寻址 blobstore;服务端会话 + CSRF;DB 任务队列;API 契约概要;M2 WBS。v0.3 已同步需求 v0.3(上游引用 + D10–D12/RPO 对齐注记)。
4. **M2 仓库骨架**——已初始化 git,提交历史含 `8b0858c`(骨架)、`ccb13e3`(进度断点)、`e82f98c`(需求 v0.3)、`c0f2d8c`(日期 2026):
   - `backend/` Maven reactor(`pnas-backend` → `pnas-common` + `pnas-server`),Spring Boot 3.3.5 / Java 21;
   - 服务入口 `PnasServerApplication` + `application.yml`(环境变量化配置);
   - `frontend/` Vue 3 + TS + Vite(Element Plus/Pinia/Router/axios 已入依赖);
   - `deploy/` docker-compose(db + app + web/nginx)、两个 Dockerfile、nginx 反代配置、`.env.example`;
   - 顶层 `README.md`、`.gitignore`、`docs/`(需求 v0.3 / 架构 v0.3 / 进度)。
5. **前端构建已验证通过**(`npm run build`:vue-tsc 类型检查 + vite 打包 OK)。
6. **后端编译验证** —— 未完成:本机默认 JDK 8,需 JDK 21(见下"工具链")。

## 工具链断点(重要)

- **便携 JDK 21**:`.tools/temurin21.tar.gz` 仅下载 13MB/190MB 即被取消(2026-09 会话)。续传/重试命令(在仓库根):
  ```bash
  mkdir -p .tools
  curl -fL -C - -o .tools/temurin21.tar.gz \
    "https://api.adoptium.net/v3/binary/latest/21/ga/mac/aarch64/jdk/hotspot/normal/eclipse"
  tar -xzf .tools/temurin21.tar.gz -C .tools
  .tools/jdk-21*/bin/java -version   # 验证
  ```
  - 构建后端时设置:`export JAVA_HOME=/Users/xiao/hui/project/PNAS/.tools/jdk-21.0.12.1+1`(以实际目录为准)。
  - 提示:Adoptium 官方源较慢(~65KB/s),可考虑镜像或换时段。
- **Homebrew 不可用**:`/opt/homebrew` 目录属 root(曾被以 root 运行),普通用户无法安装;修复需 `sudo chown -R xiao /opt/homebrew ...`(需人工授权)。
- **npm 系统缓存损坏**(root 属主):已用项目内缓存绕过:
  ```bash
  cd frontend && npm install --cache .npm-cache --no-audit --no-fund
  ```
- **Docker daemon 状态异常**(`docker info` 报错):Docker Desktop 未运行或 CLI 与 daemon 不匹配;需要时先人工确认 `docker ps`。
- 本机为 Apple Silicon(macOS 15.7.5),JDK 8(x86_64)仅为系统默认。
- **Superpowers 技能集已装**(用户级 `~/.dsh/skills`,2026):brainstorming / writing-plans / executing-plans / TDD / code-review / 调试等 10 项;需求严谨化评审(M0-R2)即由其方法驱动。

## M2 剩余工作(下次从这里继续)

1. 完成 JDK21 就绪后:`cd backend && mvn -DskipTests package` 验证骨架编译(首次需下载依赖,较慢);
2. Flyway `V1__init.sql`:建表(users/groups/nodes/file_versions/version_chunks/acl_entries/upload_sessions/jobs/audit_events/http_sessions 等)+ 种子(管理员、根目录);
3. `auth` 模块:登录/登出/会话(DB)/CSRF/**默认仅管理员建用户**(需求 D12);
4. `iam` 模块:ACL 模型 + 判定引擎 + 单测矩阵;
5. `blobstore`:内容寻址读写/校验/引用计数,先打通"分块 → tmp 校验 → blobs"链路;
6. `files` + `uploads` API:目录 CRUD、三端点分块上传、Range 下载、回收站、版本化写入(FR-FS-04);
7. `job` 模块:DB 任务队列 + 调度(先服务缩略图/扫描);
8. 前端基础 UI:登录页、文件浏览器、断点续传上传、删除/恢复;
9. 集成测试(Testcontainers + PostgreSQL)+ ArchUnit;docker compose 联调验收(出口标准:2 账号互不可见日常可用、大文件可断点续传、误删可恢复)。

## 参考命令速查

```bash
# 前端开发
cd frontend && npm run dev        # Vite(5173,代理 /api → :8080)

# 后端(需 JAVA_HOME 指向 JDK21)
cd backend && mvn spring-boot:run # 需本地 PostgreSQL 或 docker compose up -d db

# 一键部署
cd deploy && cp .env.example .env && docker compose up -d --build
```

### M4a 合并
- PR **#3** 已合并(`bcbc4c9`,merge commit),`main` 与 `m4a-backup` 树一致;合并后后端 156/156、Agent 60/60 复跑通过。
