# PNAS 恢复手册

适用于 M6a（V15），延续 M4b 的 FR-BACKUP-06。出站快照包含 PostgreSQL 数据库（不导出 `gc_source` 行）和该库中各文件版本引用的块。文件块存放在目标的共享块池 `blobs/<前两位>/<SHA-256>`，同一目标下的多份快照可引用同一个块。缩略图可以重建；出站块池不等于源卷快照，不能保证找回人工海报等派生内容。需要这些内容时还须独立备份源卷。

## 0. 发布前、新建与升级

1. **发布或迁移前**停止所有写入、worker 和调度，禁止其他实例连接。保留同一静止点的数据库、源数据目录完整快照，以及独立可恢复的备份和审计。记录数据库、schema、卷标、挂载设备和恢复点，隔离试还原。不要在用户库验证实删。手工读取、替换块或还原期间也须停写和停 GC。
2. 使用与目标版本匹配的 Flyway 迁移到 [V15](../backend/pnas-server/src/main/resources/db/migration/V15__m6a_gc_source_binding.sql)，全程离线。确认成功历史、目标 schema 和触发器。V15 不会建立可信绑定，只会关闭既有 GC 实删并更换证据代次。**两开关都要检查**：以受控事务将 `app_settings` 中 `storage.policy` 的 `trashEnabled`、`gcEnabled` 都设为 JSON 布尔 `false`，保留原天数，提交后再查；无设置行时默认 30 天、两项关闭。处置在途维护任务；灾难恢复按 §3.3 先隔离旧状态。
3. **离线绑定新源卷**：在与应用相同的挂载命名空间核对新卷与库的配对、挂载来源、属主、独占写权限及备份目标不重叠。根路径用规范绝对路径，逐级排除链接、歧义和嵌套挂载。核实 `blobs`、`derived`、`derived/thumbs` 为本卷的真实目录。新建或仅恢复块时，在已核定的新卷上预建缺少的目录；已有卷目录异常缺失时不能补建冒充原卷。不能凭启动成功或目录存在登记。根下用独占新建方式创建 `.pnas-source-<全新小写随机 UUID>`，零字节、普通文件、单链接，绝不覆盖或复用旧标识。用不跟随链接的 `lstat` 逐项核实同设备。向空的 `gc_source` 显式登记唯一一行，按下表顺序复核；标识或设备不稳定时不要启用实删。

   | 字段 | 值 |
   |---|---|
   | `singleton`, `source_id`, `device` | `true`、新 UUID、源根 `st_dev` |
   | `root_inode`, `marker_inode`, `blobs_inode`, `derived_inode`, `thumbs_inode` | 源根、标识、`blobs`、`derived`、`derived/thumbs` 各自的 `st_ino` |

4. 按 §3.4 核验、预览、审核。换绑触发器更换 `gc_epoch`，历史时间不得沿用。不得停用 `gc_chunk`、`gc_version`、`gc_poster`、`gc_upload` 或 `reset_gc_source_epoch` 后沿用旧证据。应用须支持 Unix 文件键、链接计数与安全目录句柄；不满足条件时停止实删，不绕过校验。

## 1. 误删或误覆盖

- **误删文件或目录**。用原属主登录「文件 → 回收站」，恢复最外层条目，原父目录须活动且可写。重名依次追加 ` (restored)`、` (restored 2)` 等后缀，保留 ACL，现行共享可能重新生效。子孙独立删除标记仍在。原媒体库范围未变时，核对人工标题、简介和海报；不要按同名记录清理。`NODE_RESTORE` 审计只按标识追溯，不含文件名。
- **误覆盖文件**。属主或管理员在「版本历史」下载指定版并核对哈希，再确认回滚。回滚追加新版本，不改旧历史。当前版已变化会返回 409，刷新后重新确认。下方只读提取是离线备用方法。
- **永久清除后**。停止清理，保留候选、审计、任务结果及现场快照；只能从清除前的独立备份隔离恢复，再核对所需版本。回退程序或在磁盘上看见旧块都不能恢复已删元数据。数据库回滚也不能撤销文件删除。
- **恢复桌面 Agent 备份**。在新机器使用能访问 NAS 的设备配置和有效设备令牌，`--path` 可指定备份根下的文件或目录。建议先恢复到空目录，Agent 会按服务端清单验证内容。确需覆盖本地同名文件时加 `--overwrite`。

```bash
pnas-agent restore --config ~/.pnas-agent/config.json \
  --path 'Files/项目资料' --dest ./restored
```

运维提取历史内容时，使用有权读取指定文件的工单、PNAS 只读数据库连接和同一份数据库对应的块目录。下例按块序号读取并逐块验哈希，输出到新的本地文件。执行前先在数据库中核对该节点与版本实际存在。示例也适用于空文件。

```bash
set -euo pipefail
export PNAS_DATA_DIR=/srv/pnas/data
NODE_ID='填入文件节点 UUID'
VERSION_NO=1
OUTPUT=./recovered-version.bin
chunks=$(mktemp)
trap 'rm -f "$chunks"' EXIT
psql -X -v ON_ERROR_STOP=1 -At -F ' ' -v node="$NODE_ID" -v version="$VERSION_NO" >"$chunks" <<'SQL'
SELECT v.size_bytes, c.blob_hash, c.size_bytes
FROM file_versions v LEFT JOIN version_chunks c ON c.version_id = v.id
WHERE v.node_id = :'node'::uuid AND v.version_no = :'version'::int
ORDER BY c.seq;
SQL

python3 - "$chunks" "$PNAS_DATA_DIR" "$OUTPUT" <<'PY'
import hashlib, pathlib, re, sys

rows = pathlib.Path(sys.argv[1]).read_text().splitlines()
if not rows:
    sys.exit("未找到指定版本")
output = pathlib.Path(sys.argv[3])
version_size = int(rows[0].split(" ")[0])
written = 0
with output.open("xb") as restored:
    try:
        for row in rows:
            _, sha, size = row.split(" ")
            if not sha and version_size == 0:
                continue
            if not re.fullmatch(r"[0-9a-f]{64}", sha):
                raise ValueError(f"非法块哈希 {sha}")
            block = (pathlib.Path(sys.argv[2]) / "blobs" / sha[:2] / sha).read_bytes()
            if len(block) != int(size) or hashlib.sha256(block).hexdigest() != sha:
                raise ValueError(f"块校验失败 {sha}")
            restored.write(block)
            written += len(block)
        if written != version_size:
            raise ValueError("恢复文件大小与版本记录不符")
    except Exception:
        output.unlink()
        raise
PY
```

## 2. 巡检发现单块损坏或缺失

1. 在 Web 管理员「备份」页查看巡检记录，记下运行 ID。在源库中查询详情。`corrupted` 含期望哈希、期望大小和实测值，`missing` 为缺失块哈希数组。若 `truncated` 为 `true`，详情仅列出部分样本，修复当前批次后再跑巡检定位后续异常。

   ```sql
   SELECT id, status, blobs_missing, blobs_corrupted, detail
   FROM scrub_runs
   WHERE id = '<巡检运行 UUID>';
   ```

2. 从可读的出站目标共享块池取同一哈希的块。按 PNAS 服务账号执行下列命令，将块暂存到源分片目录，校验暂存文件的 SHA-256 后在同一文件系统内原子替换。若目标缺块或校验失败，换另一个独立备份目标取块。

   ```bash
   set -euo pipefail
   TARGET=/mnt/pnas-outbound
   PNAS_DATA_DIR=/srv/pnas/data
   SHA='填入对应的 64 位 SHA-256'
   [[ "$SHA" =~ ^[0-9a-f]{64}$ ]]
   SHARD="${SHA:0:2}"
   DEST="$PNAS_DATA_DIR/blobs/$SHARD"
   mkdir -p "$DEST"
   TMP=$(mktemp "$DEST/.repair.XXXXXX")
   trap 'rm -f "$TMP"' EXIT
   cp "$TARGET/blobs/$SHARD/$SHA" "$TMP"
   python3 - "$TMP" "$SHA" <<'PY'
   import hashlib, pathlib, sys
   if hashlib.sha256(pathlib.Path(sys.argv[1]).read_bytes()).hexdigest() != sys.argv[2]:
       sys.exit("出站块 SHA-256 校验失败")
   PY
   chmod 600 "$TMP"
   mv -f "$TMP" "$DEST/$SHA"
   ```

3. 用管理员点击「立即巡检」，或调用 `POST /api/v1/backup/scrub/run`。确认新一轮为 `SUCCESS`，缺失和损坏均为 0。抽查曾引用该块的文件。

## 3. 整机灾难恢复

### 3.1 准备隔离环境并选定快照

- 在私有网络上准备一台主机或隔离实例，使用兼容的 PNAS 版本和 PostgreSQL 16，准备全新空数据库、空数据目录，以及数据库凭据和部署所需的 TLS 材料。验证期间将 HTTP 绑定本机或只允许运维访问，生产客户端继续隔离。
- 备份源端应停止写入该目标。将目标只读挂载到恢复环境，或读一份不会被轮换删除的目标副本。出站块池与选定快照目录必须来自同一目标。
- 选择一份已发布的快照，核对 `manifest.json` 的创建时间和数据回退范围。记录本次 RTO 起点。以下示例的数据库连接通过 `PGHOST`、`PGPORT`、`PGUSER` 和 `PGDATABASE` 指向**隔离用的新库**，用 `.pgpass` 或部署密钥提供密码。建库和导入都使用恢复实例的数据库角色。

### 3.2 校验、恢复块并导入数据库

在仓库根执行。脚本先验证格式版本、快照 ID、压缩包字节数和 SHA-256，再校验清单内每一个块的路径、大小和 SHA-256。全部通过才向空目录写入 `blobs/`。

```bash
set -euo pipefail
TARGET=/mnt/pnas-outbound
SNAPSHOT_ID='填入 snapshots 下选定的快照 ID'
export PNAS_DATA_DIR=/srv/pnas-recovered/data
bash scripts/restore-drill.sh --restore-blobs "$TARGET" "$SNAPSHOT_ID" "$PNAS_DATA_DIR"

# 示例连接，请填入隔离库实际地址与角色
export PGHOST=127.0.0.1 PGPORT="${RECOVERY_DB_PORT:?填写已核实的隔离库端口}" PGUSER=pnas_recovery PGDATABASE=pnas_recovery
createdb --maintenance-db=postgres --template=template0 "$PGDATABASE"
gzip -dc "$TARGET/snapshots/$SNAPSHOT_ID/db.sql.gz" \
  | psql -X -v ON_ERROR_STOP=1 --single-transaction -f -
```

若任一命令失败，保留日志，排查后使用新的空库和空目录重试。使用完整 SQL 恢复 schema、数据、迁移历史及触发器。运行 PNAS 的账号需要能读写恢复目录。

### 3.3 恢复库首次启动前隔离

先阻断外部访问、出站投递和原目标挂载，停所有执行者；不要依靠启动后再改开关。物理还原和外部备份同样适用。先离线迁移到 V15，核对 `current_database()`、`current_schema()`、服务器身份与还原记录，归档原审计、任务、候选和绑定。确认仅有本次维护连接且不会有新连接。以下事务**仅用于已核实的隔离还原库**，不是故障现场的清理脚本。整机重建一次性终止历史在途任务，包括 `trash.expire` 和 `storage.gc` 的 `QUEUED`、`RUNNING` 及等待退避的 `FAILED`；不要把 `RUNNING` 直接重置为排队。

出站快照只保存已发布版本引用的块。数据库里的 `OPEN` 记录即使显示所有分块已收齐，也不能证明这些块随快照还原。**仅在隔离还原库**取消全部 `OPEN` 会话，保留 `COMPLETE` 回执；通知用户重新选择源文件、重新上传，不能沿用旧进度。正常运行库不执行此操作。

```sql
BEGIN;
UPDATE outbound_backup_targets SET enabled=false WHERE enabled;
INSERT INTO app_settings(key,value)
VALUES ('storage.policy','{"retentionDays":30,"trashEnabled":false,"gcEnabled":false}')
ON CONFLICT (key) DO UPDATE SET updated_at=now(),
  value=app_settings.value || '{"trashEnabled":false,"gcEnabled":false}'::jsonb;
UPDATE jobs SET state='DEAD', finished_at=now(), error='整机恢复时终止历史任务'
WHERE state IN ('QUEUED','RUNNING','FAILED');
UPDATE upload_sessions SET state='CANCELLED', version=version+1 WHERE state='OPEN';
DELETE FROM gc_candidates;
DELETE FROM gc_source;
COMMIT;
SELECT value FROM app_settings WHERE key='storage.policy';
SELECT (SELECT count(*) FROM outbound_backup_targets WHERE enabled) AS enabled_targets,
       (SELECT count(*) FROM jobs WHERE state IN ('QUEUED','RUNNING','FAILED')) AS pending,
       (SELECT count(*) FROM upload_sessions WHERE state='OPEN') AS open_uploads,
       (SELECT count(*) FROM gc_candidates) AS candidates,
       (SELECT count(*) FROM gc_source) AS bindings;
```

两开关必须均为 `false`，五个计数都必须为 0。按 §0 在新根离线重新登记并复核绑定。核对引用和快照哈希，确认 Webhook、原备份路径和其他外部副作用仍被隔离。**首次启动保持调度关闭**，仅监听隔离回环端口；密码由部署环境注入，不引导新管理员。

```bash
: "${RECOVERY_PORT:?填写本次恢复实例的空闲回环端口}"
export PNAS_DB_URL="jdbc:postgresql://$PGHOST:$PGPORT/$PGDATABASE"
export PNAS_DB_USER="$PGUSER"
PNAS_BOOTSTRAP_ADMIN_PASSWORD= PNAS_REQUIRE_TLS=false \
  java -jar /path/to/pnas-server.jar --server.address=127.0.0.1 --server.port="$RECOVERY_PORT" \
  --pnas.jobs.scheduler-enabled=false
```

### 3.4 先预览，再验收和切换

1. 确认健康、原管理员和成员登录及权限，核对当前文件和历史版哈希。交互管理员复查两项实删均关闭，分别提交新的 `TRASH`、`GC` 预览，记下任务 ID。停调度时任务应只排队；确认没有旧任务或实删请求，再保留网络隔离和两开关关闭，重启开启 worker（`--pnas.jobs.scheduler-enabled=true`）。此时每日维护也只能预览。检查两个新 ID 均成功、`dryRun=true`、无失败或忙碌跳过、删除为零，审计和计数相符。不能把旧成功任务当作本轮扫描。
2. 管理员发起新巡检，确认 `SUCCESS`、缺失和损坏均为 0，块数与清单相符。重建媒体索引，等待 `media.reindex`、`media.scan`、`media.thumb`，抽查 JPEG 缩略图及人工资料。记录快照、块数、分阶段耗时和总 RTO；有异常则停止，不切换。
3. 确认旧实例不再运行，恢复 TLS 与客户端访问。逐一确认出站目标挂载、保留策略及独占权限，再分别启用、试备份。自动清除与 GC 仍默认关闭；审核预览后由交互管理员分别决定是否启用。GC 必须自新绑定下首次无引用起满 24 小时，再由另一轮排他复查。不能修改时间、搬用旧候选或直接删块。

### 3.5 清理异常处理

先停自动清理、关闭两项实删，停止所有实例和写入，保留候选与审计。核实执行者、会话锁、数据库连接、源卷、引用、触发器及备份完整性，再重新预览。进程断连后旧会话锁可能已经消失，其他实例未必知道该进程仍在使用文件。不能凭运行时长认定任务失效。运行中维护任务不能取消（409）；排队及待重试任务也须核实，重试仍受开关和同类任务去重限制。按实际引用、磁盘和已提交批次核对，不能将累计释放量重复算作本次增量，也不能根据文件消失估算未提交的释放量。

## 4. 本机演练

需要 JDK 21、Maven 离线依赖、本地 Docker Unix 套接字和已缓存的 `postgres:16-alpine`、Python 3.11+、`lsof`、`gzip`。从仓库根在干净环境执行 `bash scripts/restore-drill.sh`。演练自建带标记的容器、源库、目标库、回环端口、源目录和独立出站目标。脚本内部指定 `PNAS_DRILL_DB_CONTAINER`、`PNAS_DRILL_SRC_PORT`、`PNAS_DRILL_DST_PORT`，不再接受外部容器、端口、保留现场或报告路径覆盖。stdout 输出 JSON，需留档时自行写入**全新**报告，勿覆盖既有报告。`--restore-blobs` 是 §3.2 单独的人工还原模式，隔离验收入口不能透传此参数。

2026-12-13 完整回归中的独立恢复演练 **33/33**，5 块全检，RTO **25.035 秒**，仅代表小样本。另验证未发布独有块不在快照内、旧 OPEN 首启前已失效且不能再提交，原 COMPLETE 回执仍可重放。还原后在未启动的临时库模拟开启两开关、旧候选、旧绑定和六个在途维护任务，核验处置后才停调度首启、排队预览。完整回归另见 [M6a 交付记录](m6a-delivery.md)。下表为 M4b **历史结果**，不是当前运行参数。

### 本机实测报告

2026-12-04 15:57:27（UTC+08:00）执行 `bash scripts/restore-drill.sh`，退出码 0，**PASS=22 / FAIL=0**。

| 项目 | 实测 |
|---|---|
| 快照 | `2026-12-04T07-57-39.187Z_b53d7348`，创建于 15:57:39.187（UTC+08:00） |
| 恢复环境 | JDK 21，Docker `pnas-acc-db`，PostgreSQL 16.15（本机映射 55432），源端口 8094，恢复端口 8095 |
| 隔离数据库 | `pnas_drill_src_648864275e` → `pnas_drill_dst_648864275e` |
| `pg_dump` 配置 | Spring Boot 通过 `PNAS_BACKUP_PGDUMPCOMMAND_0` 等索引变量绑定列表，实测从容器内执行 `pg_dump` 并成功生成快照 |
| 校验数据量 | 5 个块，共 4,461,961 字节。数据库压缩包 8,341 字节 |
| 校验快照 / 复制块 | 0.003 秒 / 0.002 秒 |
| 导入数据库 / 隔离、启动与验收 | 0.543 秒 / 10.876 秒 |
| 总 RTO（SC-6） | **11.425 秒，≤ 12 小时**。从源实例关停后开始恢复，到恢复实例验收完成 |

两位原用户均可登录，成员访问管理员私有文件返回 403。三个当前文件和第一版历史文件的 SHA-256 全部一致。审计事件和不可变触发器恢复成功。巡检 `SUCCESS`，5 个块均已检查，缺失和损坏均为 0。恢复实例从空派生目录重建缩略图，JPEG 端点返回 `200 image/jpeg`。
