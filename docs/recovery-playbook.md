# PNAS 恢复手册

适用于 M4b，对应 FR-BACKUP-06。出站快照包含 PostgreSQL 全库和该库中各文件版本引用的块。文件块存放在目标的共享块池 `blobs/<前两位>/<SHA-256>`，同一目标下的多份快照可引用同一个块。缩略图等 `derived/` 内容在恢复后重建。

## 1. 误删或误覆盖

- **误删文件或目录**。用原属主登录 Web，在「文件 → 回收站」找到条目并点「恢复」。回到原目录核对名称和内容。同名冲突时恢复条目会带 `(restored)` 后缀。
- **误覆盖文件**。在文件行打开「版本历史」，按时间和大小确认所需版本。Web 可查看版本元数据，历史版本内容可由运维人员按下面的命令提取。先把导出的文件上传到其他名称并核对内容，确认后再以原名重新上传，形成一个新版本。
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
export PGHOST=127.0.0.1 PGPORT=55432 PGUSER=pnas_recovery PGDATABASE=pnas_recovery
createdb --maintenance-db=postgres --template=template0 "$PGDATABASE"
gzip -dc "$TARGET/snapshots/$SNAPSHOT_ID/db.sql.gz" \
  | psql -X -v ON_ERROR_STOP=1 --single-transaction -f -
```

若任一命令失败，保留日志，排查后使用新的空库和空目录重试。使用完整 SQL 恢复 schema、数据、迁移历史及触发器。运行 PNAS 的账号需要能读写恢复目录。

### 3.3 隔离原调度并启动

首次启动前，**仅在恢复库**停用从快照带回的所有出站目标，结束可重试与未完成的历史任务。保留历史运行记录。持续隔离其他生产目标路径和网络。

```bash
psql -X -v ON_ERROR_STOP=1 --single-transaction <<'SQL'
UPDATE outbound_backup_targets SET enabled = false WHERE enabled;
UPDATE jobs
SET state = 'DEAD', finished_at = now(), error = '整机恢复时终止历史任务'
WHERE state IN ('QUEUED', 'RUNNING', 'FAILED');
SQL
psql -X -v ON_ERROR_STOP=1 -c 'SELECT id, path, enabled FROM outbound_backup_targets;'
```

确认目标全部停用后启动兼容版本。示例沿用上一步的隔离库地址和数据目录。`PNAS_DB_PASSWORD` 由部署环境单独注入，恢复用户来自快照。

```bash
export PNAS_DB_URL="jdbc:postgresql://$PGHOST:$PGPORT/$PGDATABASE"
export PNAS_DB_USER="$PGUSER"
PNAS_BOOTSTRAP_ADMIN_PASSWORD= PNAS_REQUIRE_TLS=false \
  java -jar /path/to/pnas-server.jar --server.address=127.0.0.1 --server.port=8095 \
  --pnas.jobs.scheduler-enabled=true
```

### 3.4 验收、重建缩略图并切换

1. 确认 `/actuator/health` 正常。用原管理员和原普通成员分别登录，核对目录与权限，确认成员访问管理员私有文件受拒。下载样本并与恢复前哈希比对，核对版本列表并抽验历史版本。
2. 在管理员备份页发起巡检。等待 `SUCCESS`，检查缺失、损坏均为 0，检查块数与快照清单匹配。
3. 在管理员「任务」页点「重建媒体索引」（`POST /api/v1/media/reindex`）。等待 `media.reindex` 及后续的 `media.scan`、`media.thumb` 完成，打开时间线，抽验 JPEG 缩略图端点返回 `200 image/jpeg`。验收完成时停止 RTO 计时，记录快照 ID、校验块数、压缩包大小、分阶段耗时与总 RTO。
4. 确认旧实例及其调度已停止后，恢复面向客户端的生产访问和 TLS。逐个核对出站目录的挂载、权限和保留策略，确认目标由当前实例独占写入后启用，再手动触发并确认一份备份成功。

## 4. 本机演练

默认模式需要 JDK 21、Maven、Docker、Python 3.11+ 和 `gzip`。脚本通过容器的 `POSTGRES_USER`、`POSTGRES_PASSWORD` 建立连接，创建随机后缀的独立源库与恢复库。HTTP 只监听回环地址。报告为 stdout JSON，进度和诊断走 stderr，任何失败均返回非零。

```bash
bash scripts/restore-drill.sh
PNAS_DRILL_REPORT_PATH=./restore-report.json bash scripts/restore-drill.sh
```

可用 `PNAS_DRILL_DB_CONTAINER` 改容器名（默认 `pnas-acc-db`），用 `PNAS_DRILL_SRC_PORT` 或 `PNAS_DRILL_DST_PORT` 改端口（默认 8094、8095）。脚本退出时会关闭 Java 实例并删除本轮临时库与目录。`PNAS_DRILL_KEEP=1` 会保留本轮库、数据和日志供检查，Java 实例仍会退出。保留现场用完后删除报告中列出的临时库和目录。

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
