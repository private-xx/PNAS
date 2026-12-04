# M4b NAS 出站备份、完整性巡检、站内告警与恢复演练设计

> 承接 M4a 的设备备份。上游基线为需求 FR-BACKUP-05/06/07、FR-SYS-04/06、SC-6，以及架构 §5、§6.4、§6.8 和 §6.10。
> [需求分析](../../requirements-analysis.md) · [架构设计](../../architecture-design.md) · [M4a 设计](2026-10-24-m4a-backup-agent-design.md)

## 1. 目标与出口标准

NAS 可将 PostgreSQL 元数据和所引用的文件块备份到独立挂载目录，定期校验源数据，在站内报告异常，并用一份快照在隔离环境演练整机恢复。

| # | 出口标准 | 验证方式 |
|---|---|---|
| E1 | 管理员可配置 `LOCAL_DIR` 目标，手动触发或按间隔备份，查看上次成功时间、运行统计和失败原因（FR-BACKUP-05/07） | 对同一目标先全量备份，再改一个文件。验证第二份快照复用未变块，手动和定时运行均有记录 |
| E2 | 每目标按份保留快照，目标端清理无引用块（FR-BACKUP-05） | 超过保留份数后验证旧快照被移除，仍被任一保留快照引用的块可读 |
| E3 | `backup.scrub` 定期校验文件块并记录缺失或哈希错误（FR-SYS-06） | 分别删除和改写测试数据块。验证巡检记录包含对应 SHA-256，管理员收到告警 |
| E4 | 用户可查看自己的通知与未读数，单条或批量标记已读。四类异常可自动发送站内告警（FR-BACKUP-07、FR-SYS-04） | 集成测试覆盖账号隔离、分页、已读与冷却去重。逐类触发异常并核对收件人与通知内容 |
| E5 | 可按手册恢复文件、目录和整机。整机恢复演练留存报告，RTO ≤ 12 小时（FR-BACKUP-06、SC-6） | 运行 `scripts/restore-drill.sh`，核对恢复后的元数据、权限、文件下载与哈希，记录耗时 |

## 2. 范围与阶段

- NAS 出站备份使用 `LOCAL_DIR`。外接盘、远端文件系统以独立挂载目录接入。每个目标有一个共享块池，各份快照共用该池。
- 数据完整性巡检覆盖源端被文件版本引用的块。错误定位到 SHA-256，派生缓存按需重建。
- 站内通知支持普通用户和管理员，告警逻辑通过通知服务发出。保留 `NotificationChannel` 供 M5 增加邮件与 Webhook。
- 恢复交付包含整机恢复手册与 `scripts/restore-drill.sh`。源端版本轮换、源端 blob GC 留待独立阶段。对象存储目标和 Agent 服务端配置下发另议。
- M4b-T1 交付设计、V7 迁移和通知后端。出站任务、巡检任务、自动告警接线、Web 页面和恢复演练在后续阶段交付。

## 3. 出站备份

### 3.1 数据库快照

`DatabaseDumper` 是可插拔接口。默认执行本机标准 `pg_dump`，支持配置可执行文件与参数列表，例如 `docker exec <postgres-container> pg_dump …`。使用参数数组启动进程，按数据源配置传递连接信息，备份记录只保留脱敏后的失败原因。出站任务交付时由 `backend/Dockerfile` 安装 `postgresql-client`，客户端版本须支持当前 PostgreSQL 服务端。

备份在只读 `REPEATABLE READ` 事务中导出 PostgreSQL 快照。用同一数据库视图读取 `version_chunks` 的去重块清单，向 `pg_dump` 传入 `--snapshot`，保留导出事务直至 dump 完成。用 `pg_dump` 的 SQL 输出生成 `db.sql.gz`，记录压缩文件大小与 SHA-256。

### 3.2 目录与发布

```text
<target>/
├── blobs/<xx>/<sha256>
└── snapshots/<snapshotId>/
    ├── db.sql.gz
    └── manifest.json
```

`<xx>` 是 SHA-256 的前两个十六进制字符。清单包含格式版本、快照 ID、创建时间、数据库压缩包的大小与 SHA-256，以及去重后的块 SHA-256 和大小。复制新块时验证内容哈希，复用已有块前验证其完整性。缺块、哈希不匹配或 `pg_dump` 失败会导致运行失败。块和快照先写入目标端临时位置，全部就绪后在同一文件系统内原子发布。

同一目标目录的发布、轮换与 GC 串行。配置时校验目标与源数据目录隔离，拒绝目标目录重叠。发布成功后只保留最新 `retention_count` 份快照（默认 7）。块 GC 以所有保留快照的清单并集为保护集，只删除目标块池中无引用的块。清单无法读取或解析时停止删除。失败运行保留在运行记录中，已发布快照仍可用于恢复。

## 4. 巡检与站内告警

`backup.scrub` 按块 SHA-256 分批遍历源端文件版本所引用的去重集合，流式计算文件哈希。运行记入 `scrub_runs`，分别统计检查、缺失及损坏块数量，详情留存有界样本。全部通过为 `SUCCESS`，发现缺失或损坏为 `CORRUPTED`，任务异常中止为 `FAILED`。周期任务与手动触发共用执行入口，同一时刻只运行一轮。

四类自动告警采用以下接线约定。

| 类别 | 触发 | 级别与收件人 | 冷却维度 |
|---|---|---|---|
| `AGENT_BACKUP_FAILED` | 设备运行终态为 `PARTIAL` 或 `FAILED` | `WARN`，设备属主 | 设备 ID |
| `OUTBOUND_BACKUP_FAILED` | 出站备份运行失败 | `WARN`，活跃管理员 | 目标 ID |
| `SCRUB_CORRUPTION` | 巡检发现缺失或损坏块 | `CRITICAL`，活跃管理员 | 巡检类别 |
| `DISK_SPACE_LOW` | 源数据盘或已启用出站目标低于配置的可用空间阈值 | `WARN`，活跃管理员 | 存储路径 |

通知支持 `INFO`、`WARN`、`CRITICAL`。冷却按收件人与 `dedupe_key` 判定，空 key 或非正冷却时长直接发送。站内通道在数据库中写入通知。其他通道通过 `NotificationChannel.dispatch(Notification)` 注册。用户操作仅作用于自己的通知，跨用户标记与记录不存在均返回 404。

## 5. 数据模型（V7）

| 表 | 字段与约束 | 查询索引 |
|---|---|---|
| `outbound_backup_targets` | UUID 主键，名称唯一，类型 `LOCAL_DIR`，路径必填，保留份数默认 7、间隔小时默认 24（均至少为 1），启用标志、上次运行和创建/更新时间 | 名称唯一索引 |
| `outbound_backup_runs` | UUID 主键，关联目标（级联删除），触发方式 `MANUAL/SCHEDULED`，状态 `RUNNING/SUCCESS/FAILED`，快照 ID、起止时间、数据库大小、总块/复制/跳过数量、复制字节、轮换份数、错误 | `(target_id, started_at desc)` |
| `scrub_runs` | UUID 主键，状态 `RUNNING/SUCCESS/CORRUPTED/FAILED`，起止时间、检查/缺失/损坏数、JSONB 详情、错误 | `(started_at desc)` |
| `notifications` | UUID 主键，关联用户（级联删除），级别、类别、标题、正文、去重 key、已读时间、创建时间 | `(user_id, created_at desc, id desc)`，同键未读部分索引，`(user_id, dedupe_key, created_at desc)` 非空 key 部分索引 |

列定义和默认值见 [V7 迁移](../../../backend/pnas-server/src/main/resources/db/migration/V7__m4b_outbound_and_notifications.sql)。

## 6. API 契约（`/api/v1`）

| 方法 | 路径 | 请求与响应 | 权限 |
|---|---|---|---|
| GET | `/notifications?unreadOnly=false&cursor=&limit=50` | `{items, nextCursor}`。每条含 `id, level, category, title, body, readAt, createdAt` | 登录用户 |
| GET | `/notifications/unread-count` | `{unreadCount}` | 登录用户 |
| POST | `/notifications/{id}/read` | 返回已读通知，重复操作保持首次已读时间 | 属主 |
| POST | `/notifications/read-all` | `{updated}`，只统计本次从未读变为已读的条数 | 登录用户 |
| GET / POST | `/backup/outbound/targets` | 列出目标和最近结果；创建接收 `name, kind, path, retentionCount, intervalHours, enabled` | 管理员 |
| PATCH / DELETE | `/backup/outbound/targets/{id}` | 更新目标或移除目标配置及其运行记录。已备份文件可用于恢复 | 管理员 |
| POST | `/backup/outbound/targets/{id}/run` | 入队 `backup.outbound`，202 返回 `{jobId}` | 管理员 |
| GET | `/backup/outbound/targets/{id}/runs?limit=50` | 目标下的运行记录，按开始时间倒序 | 管理员 |
| POST | `/backup/scrub/run` | 入队 `backup.scrub`，202 返回 `{jobId}` | 管理员 |
| GET | `/backup/scrub/runs?limit=50` | 巡检运行记录，按开始时间倒序 | 管理员 |

通知按 `created_at desc, id desc` 分页。游标为无填充 Base64URL 编码的 `<isoInstant>|<uuid>`，空值取首页，非法值返回 400。页大小夹取到 1–200。Cookie 会话的写入操作沿用 `X-CSRF` 校验。备份与巡检复用现有任务队列及任务状态查询。

## 7. 整机恢复与演练

1. 记录演练开始时间。选定一份已发布快照，在独立的新实例准备空 PostgreSQL 库和数据目录。
2. 校验 `db.sql.gz` 和清单内所有块的大小与 SHA-256。将块按分片路径写入新实例的数据目录，解压 SQL 后用 `psql` 恢复，SQL 出错立即中止。
3. 使用与快照兼容的应用版本启动恢复实例，按手册配置数据库连接、数据目录及部署密钥。演练环境隔离，避免连回生产目标或执行历史调度。
4. 核对节点、文件版本和 ACL。用管理员及普通用户验证目录访问范围，下载样本文件与历史版本并比对哈希。执行恢复后巡检，确认无缺块或损坏。
5. `scripts/restore-drill.sh` 输出快照 ID、校验数量、恢复环境、各阶段耗时和验收结果。任一项失败返回非零。RTO 从开始恢复计至应用可用且验收通过，要求 ≤ 12 小时。报告同时记录快照时间及现场数据规模。

## 8. 测试与验收

- T1 验收覆盖 V7 四张表及索引、`notify` 包依赖、匿名拒绝、账号隔离、管理员筛选、冷却去重、已读幂等及相同时间戳的分页。
- 后续出站任务测试首份备份、重复备份、失败重试、保留份数和共享块保护。巡检测试健康、缺失、损坏和读失败。
- E1–E5 的实测记录与恢复报告纳入 M4b 交付证据。
