#!/usr/bin/env bash
# 默认执行隔离恢复演练。手工恢复用法见 docs/recovery-playbook.md。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
command -v python3 >/dev/null || { echo "需要 python3" >&2; exit 2; }

exec python3 -IB - "$ROOT" "$@" <<'PY'
import contextlib
import datetime as dt
import hashlib
import http.cookiejar
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid

ROOT = Path(sys.argv[1]).resolve()
sys.path.insert(0, str(ROOT / "scripts"))
from m6a_isolation import Run, Unsafe, clean_environment, interrupt, port, safe
SNAPSHOT_ID = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}-[0-9]{2}-[0-9]{2}\.[0-9]{3}Z_[0-9a-f]{8}")
SHA256 = re.compile(r"[0-9a-f]{64}")
CHUNK_SIZE = 4 * 1024 * 1024
RTO_LIMIT = 12 * 60 * 60


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def utc_now():
    return dt.datetime.now(dt.timezone.utc).isoformat(timespec="milliseconds")


def log(message):
    print(message, file=sys.stderr, flush=True)


def add_to_digest(digest, path):
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)


def sha256(path):
    digest = hashlib.sha256()
    add_to_digest(digest, path)
    return digest.hexdigest()


def unique_keys(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, f"清单含重复键 {key}")
        result[key] = value
    return result


def snapshot_path(root, *parts, directory=False):
    path = root
    for part in parts:
        path /= part
        require(not path.is_symlink(), f"快照路径包含符号链接 {path}")
    require(path.is_dir() if directory else path.is_file(), f"快照路径缺失或类型错误 {path}")
    return path


def verify_file(path, size, checksum):
    require(type(size) is int and size >= 0 and path.stat().st_size == size, f"字节数错误 {path}")
    require(isinstance(checksum, str) and SHA256.fullmatch(checksum) and sha256(path) == checksum,
            f"SHA-256 错误 {path}")


def verify_snapshot(target, snapshot_id):
    require(SNAPSHOT_ID.fullmatch(snapshot_id), "快照 ID 格式错误")
    snapshot = snapshot_path(target, "snapshots", snapshot_id, directory=True)
    manifest_path = snapshot_path(snapshot, "manifest.json")
    with manifest_path.open(encoding="utf-8") as stream:
        manifest = json.load(stream, object_pairs_hook=unique_keys)
    require(isinstance(manifest, dict) and type(manifest.get("formatVersion")) is int
            and manifest["formatVersion"] == 1 and manifest.get("snapshotId") == snapshot_id
            and manifest.get("dbFile") == "db.sql.gz", "清单版本、快照 ID 或数据库文件名错误")
    timestamp = manifest.get("createdAt")
    require(isinstance(timestamp, str), "清单缺少创建时间")
    created_at = dt.datetime.fromisoformat(timestamp.replace("Z", "+00:00"))
    require(created_at.tzinfo is not None, "清单创建时间缺少时区")
    db_dump = snapshot_path(snapshot, "db.sql.gz")
    verify_file(db_dump, manifest["dbBytes"], manifest["dbSha256"])
    require(manifest["dbBytes"] > 0, "数据库压缩包为空")
    blobs = manifest["blobs"]
    require(isinstance(blobs, list) and type(manifest.get("blobCount")) is int
            and manifest["blobCount"] == len(blobs), "清单块数错误")
    verified = {}
    for blob in blobs:
        require(isinstance(blob, dict), "清单块条目格式错误")
        sha = blob.get("sha256")
        require(isinstance(sha, str) and SHA256.fullmatch(sha) and sha not in verified, "清单块哈希无效或重复")
        path = snapshot_path(target, "blobs", sha[:2], sha)
        verify_file(path, blob["sizeBytes"], sha)
        verified[sha] = path
    return manifest, db_dump, verified


def copy_blobs(blobs, destination):
    require(not destination.is_symlink(), "恢复数据目录不能是符号链接")
    destination.mkdir(parents=True, exist_ok=True)
    require(not any(destination.iterdir()), f"恢复数据目录必须为空 {destination}")
    pool = destination / "blobs"
    pool.mkdir()
    for sha, source in blobs.items():
        shard = pool / sha[:2]
        shard.mkdir(exist_ok=True)
        shutil.copyfile(source, shard / sha)


def poll(label, predicate, timeout=120):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = predicate()
        if result:
            return result
        time.sleep(1)
    raise RuntimeError(f"等待超时 {label}")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *_):
        return None


class Api:
    def __init__(self, port, process, tag):
        self.process, self.tag = process, tag
        self.base = f"http://127.0.0.1:{port}"
        self.opener = urllib.request.build_opener(NoRedirect(), urllib.request.ProxyHandler({}),
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.csrf = ""

    def request(self, method, path, payload=None, headers=None):
        safe(self.process.poll() is None)
        headers = dict(headers or {})
        if self.csrf and method != "GET":
            headers["X-CSRF"] = self.csrf
        if payload is not None and not isinstance(payload, bytes):
            payload = json.dumps(payload).encode()
            headers["Content-Type"] = "application/json"
        request = urllib.request.Request(self.base + path, payload, headers, method=method)
        try:
            response = self.opener.open(request, timeout=10)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            safe(response.headers.get("Server") == self.tag)
            return response.code, response.headers, response.read()

    @staticmethod
    def expect(response, expected, label):
        code, headers, body = response
        require(code == expected, f"{label} 预期 HTTP {expected}，实得 {code} {body[:500]!r}")
        return headers, body

    def json(self, method, path, payload=None, expected=200):
        _, body = self.expect(self.request(method, "/api/v1" + path, payload), expected, f"{method} {path}")
        return json.loads(body)

    def login(self, username, password):
        headers, body = self.expect(self.request("POST", "/api/v1/auth/login",
            {"username": username, "password": password}), 200, f"{username} 登录")
        self.csrf = headers.get("X-CSRF-Token")
        require(self.csrf, f"{username} 登录缺少 CSRF 令牌")
        return json.loads(body)

    def upload(self, parent, filename, path):
        upload = self.json("POST", "/uploads", {"destParentId": parent, "filename": filename,
            "size": path.stat().st_size})["uploadId"]
        with path.open("rb") as source:
            for seq, chunk in enumerate(iter(lambda: source.read(CHUNK_SIZE), b"")):
                endpoint = f"/api/v1/uploads/{upload}/chunks/{seq}"
                self.expect(self.request("PUT", endpoint, chunk, {"Content-Type": "application/octet-stream",
                    "X-Sha256": hashlib.sha256(chunk).hexdigest()}), 204, endpoint)
        return self.json("POST", f"/uploads/{upload}/complete")["nodeId"]

    def wait_job(self, job_id):
        def find():
            for job in self.json("GET", "/jobs"):
                if job["id"] == job_id:
                    require(job["state"] != "DEAD", f"{job['type']} 失败 {job['error']}")
                    return job if job["state"] == "SUCCESS" else None
        return poll(f"任务 {job_id}", find)["result"]

    def thumbnail(self, asset):
        return self.request("GET", f"/api/v1/media/assets/{asset}/thumb?size=256")


def java_home():
    bundled = ROOT / ".tools/jdk-21.0.12.1+1/Contents/Home/bin/java"
    candidates = [Path(os.environ["JAVA_HOME"]) / "bin/java"] if os.environ.get("JAVA_HOME") else []
    candidates.extend([bundled, Path(shutil.which("java") or "/nonexistent")])
    for java in candidates:
        if java.is_file():
            version = subprocess.run([str(java), "-version"], capture_output=True, text=True)
            if re.search(r'version "21(?:\.|")', version.stderr):
                return java.resolve().parent.parent
    raise RuntimeError("需要 JDK 21，请设置 JAVA_HOME")


class Drill:
    def __init__(self, run):
        self.resources = run
        self.report = {"startedAt": utc_now(), "status": "FAIL", "snapshotId": None,
            "rtoLimitSeconds": RTO_LIMIT, "rtoSeconds": None, "rtoWithin12h": None,
            "phaseSeconds": {}, "assertions": []}
        self.work = None
        self.processes = {}
        self.databases = []
        self.stage = "环境准备"

    @contextlib.contextmanager
    def phase(self, label, timed_key=None):
        self.stage = label
        log(f"== {label} ==")
        start = time.monotonic()
        try:
            yield
        finally:
            if timed_key:
                self.report["phaseSeconds"][timed_key] = round(time.monotonic() - start, 3)

    def passed(self, label):
        self.report["assertions"].append({"name": label, "status": "PASS"})
        log(f"PASS {label}")

    def check(self, condition, label):
        if not condition:
            self.report["assertions"].append({"name": label, "status": "FAIL"})
            raise RuntimeError(label)
        self.passed(label)

    def docker(self, *args):
        return ["docker", "exec", *args]

    def psql(self, database, *args):
        self.resources.verify()
        safe(database == "postgres" or database in self.databases)
        return self.docker("-i", "--env", "PGPASSWORD", self.container, "psql", "-X", "-qAt",
            "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-U", self.db_user, "-d", database, *args)

    def sql(self, database, query):
        return subprocess.check_output(self.psql(database, "-c", query), env=self.db_env,
            stderr=subprocess.PIPE, text=True).strip()

    def create_database(self, database):
        safe(database in (self.src_db, self.dst_db) and database not in self.databases)
        self.sql("postgres", f'CREATE DATABASE "{database}" TEMPLATE template0')
        self.databases.append(database)
        safe(self.sql(database, "SELECT current_database() || ':' || current_user") == database + ':' + self.db_user)

    def prepare(self):
        run = self.resources
        run.verify()
        self.work = Path(tempfile.mkdtemp(prefix="drill-", dir=run.root))
        self.target = self.work / "outbound"
        self.java = java_home() / "bin/java"
        self.container = os.environ["PNAS_DRILL_DB_CONTAINER"]
        self.src_port = int(os.environ["PNAS_DRILL_SRC_PORT"])
        self.dst_port = int(os.environ["PNAS_DRILL_DST_PORT"])
        safe(self.container == run.cid and self.src_port != self.dst_port)
        self.db_user, self.db_password, self.db_port = run.user, run.password, run.db_port
        self.db_env = {**os.environ, "PGPASSWORD": self.db_password}
        suffix = secrets.token_hex(5)
        self.src_db = f"pnas_drill_src_{suffix}"
        self.dst_db = f"pnas_drill_dst_{suffix}"
        self.admin_password = secrets.token_hex(16)
        self.member_password = secrets.token_hex(16)
        self.report["environment"] = {"postgresContainer": self.container,
            "postgresVersion": self.sql("postgres", "SHOW server_version"),
            "postgresMappedPort": self.db_port, "sourceDatabase": self.src_db,
            "restoredDatabase": self.dst_db, "sourcePort": self.src_port, "restoredPort": self.dst_port,
            "pgDumpBinding": "PNAS_BACKUP_PGDUMPCOMMAND_<index>", "java": "21"}
        self.jar = run.root / "pnas-server.jar"
        if not self.jar.exists():
            self.package("backend", "-pl", "pnas-server", "-am")
            shutil.copyfile(ROOT / "backend/pnas-server/target/pnas-server-0.1.0-SNAPSHOT.jar", self.jar)

    def package(self, module, *args):
        maven = ["mvn", "-B", "-o"]
        if (ROOT / ".tools/maven-settings.xml").is_file():
            maven += ["-s", "../.tools/maven-settings.xml"]
        with (self.work / "package.log").open("a") as log_file:
            self.resources.command(maven + [*args, "package", "-DskipTests"], cwd=ROOT / module,
                env=dict(os.environ, JAVA_HOME=str(self.java.parent.parent)), stdout=log_file, stderr=subprocess.STDOUT)

    def start(self, role, database, port, scheduler=False):
        self.resources.verify()
        self.resources.verify_source(self.work / f"{role}-data")
        safe(database in self.databases and role not in self.processes and port != 8080)
        tag = "pnas-" + secrets.token_hex(16)
        # 仅加载 jar 自带配置并剥离外部运行时覆盖，数据和 HTTP 都限定在演练环境。
        env = {key: value for key, value in os.environ.items()
            if not key.startswith(("PNAS_", "SPRING_", "SERVER_", "MANAGEMENT_"))
            and key not in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")}
        env.update(PNAS_DB_URL=f"jdbc:postgresql://127.0.0.1:{self.db_port}/{database}",
            PNAS_DB_USER=self.db_user, PNAS_DB_PASSWORD=self.db_password,
            PNAS_DATA_DIR=str(self.work / f"{role}-data"), PNAS_REQUIRE_TLS="false",
            PNAS_BOOTSTRAP_ADMIN_USERNAME="admin",
            PNAS_BOOTSTRAP_ADMIN_PASSWORD=self.admin_password if role == "src" else "")
        pg_dump = ["docker", "exec", self.container, "pg_dump", "-h", "127.0.0.1", "-p", "5432"]
        env.update({f"PNAS_BACKUP_PGDUMPCOMMAND_{i}": arg for i, arg in enumerate(pg_dump)})
        with (self.work / f"{role}.log").open("a") as log_file:
            process = self.resources.spawn([str(self.java), "-jar", str(self.jar),
                f"--server.server-header={tag}",
                "--spring.config.location=classpath:/application.yml", "--server.address=127.0.0.1",
                f"--server.tomcat.basedir={self.work / f'tomcat-{role}'}",
                f"--server.port={port}", f"--pnas.jobs.scheduler-enabled={str(scheduler).lower()}", "--pnas.jobs.interval-ms=500"],
                env=env, cwd=self.work, stdout=log_file, stderr=subprocess.STDOUT)
            self.processes[role] = process
        api = Api(port, process, tag)

        def healthy():
            require(process.poll() is None, f"{role} 实例提前退出，退出码 {process.returncode}")
            # 在首个请求之前核对本轮子进程的实际监听地址，不能只看健康页。
            listener = subprocess.run(["lsof", "-nP", "-a", "-p", str(process.pid),
                "-iTCP", "-sTCP:LISTEN", "-Fn"], capture_output=True, text=True)
            if f"n127.0.0.1:{port}" not in listener.stdout.splitlines():
                return False
            try:
                if api.request("GET", "/actuator/health")[0] != 200:
                    return False
            except urllib.error.URLError:
                return False
            # Tomcat 可在引导管理员的 CommandLineRunner 提交事务前响应健康请求。
            return role != "src" or self.sql(database, "SELECT EXISTS (SELECT FROM users WHERE username = 'admin')") == "t"
        poll(f"{role} 实例健康检查", healthy)
        return api

    def stop(self, role):
        process = self.processes.get(role)
        if process is None:
            return
        self.resources.stop(process)
        self.processes.pop(role)

    def bind(self, role, database):
        safe(not self.processes and self.sql(database, "SELECT count(*) FROM pg_stat_activity "
            "WHERE datname=current_database() AND pid<>pg_backend_pid()") == "0")
        safe(self.sql(database, "SELECT version FROM flyway_schema_history WHERE success "
            "ORDER BY installed_rank DESC LIMIT 1") == "15")
        safe(self.sql(database, "SELECT count(*) FROM gc_source") == "0")
        safe(self.sql(database, "SELECT count(*) FROM app_settings WHERE key='storage.policy' AND "
            "(value->>'trashEnabled'='true' OR value->>'gcEnabled'='true')") == "0")
        uid = self.sql(database, self.resources.binding(self.work / f"{role}-data"))
        safe(uid and self.sql(database, "SELECT source_id FROM gc_source") == uid)

    def source(self):
        self.create_database(self.src_db)
        self.resources.new_source(self.work / "src-data")
        self.start("src", self.src_db, self.src_port)  # 仅空库迁移、引导，无调度
        self.stop("src")
        self.bind("src", self.src_db)
        return self.start("src", self.src_db, self.src_port, scheduler=True)

    def seed(self, admin):
        admin.login("admin", self.admin_password)
        member_data = admin.json("POST", "/users", {"username": "drill-member",
            "displayName": "Restore drill member", "password": self.member_password})
        require(member_data["role"] == "MEMBER", "演练账号必须是普通成员")
        member = Api(self.src_port, admin.process, admin.tag)
        member.login("drill-member", self.member_password)
        admin_dir = admin.json("POST", "/nodes", {"name": "drill-private"})["id"]
        member_dir = member.json("POST", "/nodes", {"name": "drill-member-files"})["id"]

        generator = self.work / "Gen.java"
        generator.write_text("""
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

class Gen {
    public static void main(String[] args) throws Exception {
        var image = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        image.setRGB(100, 100, 0xffffff);
        if (!ImageIO.write(image, "jpeg", new File(args[0]))) {
            throw new IllegalStateException("JPEG writer unavailable");
        }
    }
}
""", encoding="utf-8")
        photo, big, first, second = (self.work / name for name in ("photo.jpg", "big.bin", "v1.txt", "v2.txt"))
        subprocess.run([str(self.java), "-Djava.awt.headless=true", str(generator), str(photo)], check=True)
        big.write_bytes(os.urandom(CHUNK_SIZE + 256 * 1024))
        first.write_bytes(b"PNAS restore drill: version 1\n")
        second.write_bytes(b"PNAS restore drill: version 2\n")
        self.samples = {path.name: sha256(path) for path in (big, photo, first, second)}
        self.big = admin.upload(admin_dir, "big.bin", big)
        self.photo = admin.upload(admin_dir, "photo.jpg", photo)
        self.versioned = member.upload(member_dir, "versions.txt", first)
        self.check(self.versioned == member.upload(member_dir, "versions.txt", second),
            "覆盖上传保留同一文件节点")
        self.report["sampleSha256"] = self.samples
        # 完整接收但未提交，唯一块不能被 version_chunks 间接带入快照。
        pending = os.urandom(128)
        self.pending_hash = hashlib.sha256(pending).hexdigest()
        self.pending = uuid.UUID(admin.json("POST", "/uploads", {"destParentId": admin_dir,
            "filename": "pending.bin", "size": len(pending)})["uploadId"])
        admin.expect(admin.request("PUT", f"/api/v1/uploads/{self.pending}/chunks/0", pending,
            {"X-Sha256": self.pending_hash, "Content-Type": "application/octet-stream"}), 204, "上传未提交块")

        def source_thumbnail():
            for asset in admin.json("GET", "/media/timeline?limit=20"):
                if asset["nodeId"] == self.photo and admin.thumbnail(asset["assetId"])[0] == 200:
                    return asset["assetId"]
        self.asset = poll("源 JPEG 缩略图", source_thumbnail)

    def backup(self, admin):
        target = admin.json("POST", "/backup/outbound/targets", {"name": "drill-outbound",
            "kind": "LOCAL_DIR", "path": str(self.target), "enabled": True, "intervalHours": 24})
        self.target_id = target["id"]
        base = f"/backup/outbound/targets/{self.target_id}"
        job = admin.json("POST", base + "/run", expected=202)["jobId"]
        result = admin.wait_job(job)
        runs = admin.json("GET", base + "/runs")
        run = next(item for item in runs if item["id"] == result["runId"])
        self.check(run["status"] == "SUCCESS" and run["triggerMode"] == "MANUAL"
            and run["snapshotId"] == result["snapshotId"], "手动出站备份成功并发布快照")
        self.report["snapshotId"] = run["snapshotId"]

    def restore_db(self, dump):
        self.create_database(self.dst_db)
        with subprocess.Popen(["gzip", "-dc", str(dump)], stdout=subprocess.PIPE) as gzip:
            try:
                subprocess.run(self.psql(self.dst_db, "--single-transaction", "-f", "-"),
                    stdin=gzip.stdout, capture_output=True, env=self.db_env, check=True)
            finally:
                gzip.stdout.close()
            require(gzip.wait() == 0, "数据库压缩包解压失败")
        self.passed("空库整库导入成功（ON_ERROR_STOP）")
        self.check(self.sql(self.dst_db, "SELECT count(*) FROM gc_source") == "0",
            "出站快照不携带源卷授权")
        self.check(self.sql(self.dst_db, f"SELECT state='OPEN' AND chunk_hashes->>'0'='{self.pending_hash}' "
            f"FROM upload_sessions WHERE id='{self.pending}'") == "t", "还原库包含已收独有块的 OPEN 记录")
        # 只在本轮离线还原库模拟外部备份带回的危险状态，绝不允许这批夹具被领取。
        self.sql(self.dst_db, """BEGIN;
            INSERT INTO gc_source VALUES(true,gen_random_uuid(),1,2,3,4,5,6);
            INSERT INTO gc_candidates SELECT 'BLOB',repeat('a',64),'',now()-interval '2 days',
                repeat('b',64),1,epoch,gen_random_uuid(),gen_random_uuid() FROM gc_epoch;
            INSERT INTO app_settings(key,value) VALUES('storage.policy',
                '{"retentionDays":30,"trashEnabled":true,"gcEnabled":true}');
            INSERT INTO jobs(type,state,payload) SELECT t,s,'{"dryRun":false}'::jsonb
                FROM unnest(ARRAY['trash.expire','storage.gc']) t,
                     unnest(ARRAY['QUEUED','RUNNING','FAILED']) s;
            COMMIT;""")

    def quarantine(self):
        safe(not self.processes and self.sql(self.dst_db, "SELECT count(*) FROM pg_stat_activity "
            "WHERE datname=current_database() AND pid<>pg_backend_pid()") == "0")
        self.sql(self.dst_db, """BEGIN;
            UPDATE outbound_backup_targets SET enabled = false WHERE enabled;
            UPDATE app_settings SET value=value || '{"gcEnabled":false,"trashEnabled":false}'::jsonb,
                updated_at=now() WHERE key='storage.policy';
            UPDATE jobs SET state = 'DEAD', finished_at = now(), error = '历史任务已在恢复演练中终止'
                WHERE state IN ('QUEUED', 'RUNNING', 'FAILED');
            UPDATE upload_sessions SET state='CANCELLED', version=version+1 WHERE state='OPEN';
            DELETE FROM gc_candidates;
            DELETE FROM gc_source;
            COMMIT;""")
        self.check(self.sql(self.dst_db, "SELECT count(*) FROM outbound_backup_targets WHERE enabled") == "0"
            and self.sql(self.dst_db, "SELECT count(*) FROM jobs WHERE state IN ('QUEUED','RUNNING','FAILED')") == "0",
            "启动前已停用原出站目标并终止待执行的历史任务")
        self.check(self.sql(self.dst_db, """SELECT (SELECT count(*) FROM gc_source)=0
            AND (SELECT count(*) FROM gc_candidates)=0 AND (SELECT count(*) FROM jobs
                WHERE type IN ('trash.expire','storage.gc') AND state='DEAD' AND payload->>'dryRun'='false')=6
            AND (SELECT value @> '{"trashEnabled":false,"gcEnabled":false}' FROM app_settings
                WHERE key='storage.policy')""") == "t", "启动前关闭两开关、清空候选与旧绑定、终结六项遗留维护")
        self.check(self.sql(self.dst_db, f"SELECT state='CANCELLED' AND NOT EXISTS "
            f"(SELECT FROM upload_sessions WHERE state='OPEN') FROM upload_sessions WHERE id='{self.pending}'")
            == "t", "首次启动前已取消未提交上传")
        self.check(int(self.sql(self.dst_db, "SELECT count(*) FROM audit_events WHERE action = 'USER_CREATE'")) >= 1,
            "还原库保留源审计事件")
        audit = subprocess.run(self.psql(self.dst_db, "-c",
            "BEGIN; DELETE FROM audit_events WHERE action = 'USER_CREATE'; ROLLBACK;"),
            env=self.db_env, capture_output=True, text=True)
        self.check(audit.returncode != 0 and "audit_events is append-only" in audit.stderr,
            "恢复后审计不可变触发器仍拒绝删除")

    def preview(self):
        self.bind("dst", self.dst_db)
        admin = self.start("dst", self.dst_db, self.dst_port)
        admin.login("admin", self.admin_password)
        self.check(admin.request("POST", f"/api/v1/uploads/{self.pending}/complete")[0] == 400
            and self.sql(self.dst_db, "SELECT count(*) FROM nodes WHERE name='pending.bin'") == "0",
            "旧会话不能发布缺块版本，须重新上传")
        receipt = self.sql(self.dst_db, f"SELECT id FROM upload_sessions WHERE completed_node_id='{uuid.UUID(self.big)}'")
        self.check(admin.json("POST", f"/uploads/{uuid.UUID(receipt)}/complete")["nodeId"] == self.big,
            "已完成上传的原回执仍可重放")
        policy = admin.json("GET", "/admin/storage/policy")
        self.check(not policy["trashEnabled"] and not policy["gcEnabled"], "停调度首启复核实删开关")
        ids = [admin.json("POST", "/admin/storage/maintenance", {"type": kind})["jobId"]
               for kind in ("TRASH", "GC")]
        self.stop("dst")
        self.check(self.sql(self.dst_db, """SELECT count(*) FROM jobs WHERE state='QUEUED' AND
            type IN ('trash.expire','storage.gc') AND payload->>'dryRun'='true' AND attempt=0""") == "2",
            "恢复后仅排队两项新预览，尚无执行者")
        admin = self.start("dst", self.dst_db, self.dst_port, scheduler=True)
        admin.login("admin", self.admin_password)
        for kind, job in zip(("TRASH", "GC"), ids):
            result = admin.wait_job(job)
            self.check(result["dryRun"] and not result["failed"] and not result["deleted"]
                and not result["skipReasons"].get("BUSY") and (kind != "GC" or result["scanned"] >= 5)
                and self.sql(self.dst_db, f"SELECT count(*) FROM audit_events WHERE resource_id='{uuid.UUID(job)}' "
                    "AND action IN ('TRASH_EXPIRE','STORAGE_GC') AND detail->>'dryRun'='true'") == "1",
                f"恢复后 {kind} 新预览成功且有审计、未实删")
        return admin

    def accept(self, admin, blob_count):
        member = Api(self.dst_port, admin.process, admin.tag)
        admin.login("admin", self.admin_password)
        self.passed("恢复后原管理员登录")
        member.login("drill-member", self.member_password)
        self.passed("恢复后原普通成员登录")
        restored_targets = admin.json("GET", "/backup/outbound/targets")
        self.check(len(restored_targets) == 1 and restored_targets[0]["id"] == self.target_id
            and restored_targets[0]["enabled"] is False, "恢复实例仍保留停用的出站目标")
        private_endpoint = f"/api/v1/nodes/{self.big}/content"
        self.check(member.request("GET", private_endpoint)[0] == 403, "成员读取管理员私有文件返回 403")
        for api, node, name in ((admin, self.big, "big.bin"), (admin, self.photo, "photo.jpg"),
                                (member, self.versioned, "v2.txt")):
            _, contents = api.expect(api.request("GET", f"/api/v1/nodes/{node}/content"), 200, name)
            self.check(hashlib.sha256(contents).hexdigest() == self.samples[name], f"{name} 下载 SHA-256 一致")
        versions = member.json("GET", f"/nodes/{self.versioned}/versions")
        self.check(sorted(v["versionNo"] for v in versions) == [1, 2], "覆盖文件保留两个版本")
        node_id = uuid.UUID(self.versioned)
        hashes = self.sql(self.dst_db, f"""SELECT c.blob_hash FROM version_chunks c
            JOIN file_versions v ON v.id = c.version_id
            WHERE v.node_id = '{node_id}' AND v.version_no = 1 ORDER BY c.seq""").splitlines()
        digest = hashlib.sha256()
        for sha in hashes:
            require(SHA256.fullmatch(sha), "历史版本块哈希无效")
            add_to_digest(digest, self.work / "dst-data" / "blobs" / sha[:2] / sha)
        self.check(bool(hashes) and digest.hexdigest() == self.samples["v1.txt"], "重组历史版本 SHA-256 一致")

        def enqueue_scrub():
            response = admin.request("POST", "/api/v1/backup/scrub/run")
            if response[0] == 409:
                return None  # 首次启动的周期巡检可能正在运行。
            _, body = admin.expect(response, 202, "启动恢复后巡检")
            return json.loads(body)["jobId"]

        result = admin.wait_job(poll("手动巡检入队", enqueue_scrub))
        run = next(item for item in admin.json("GET", "/backup/scrub/runs") if item["id"] == result["runId"])
        self.report["scrub"] = {key: run[key]
            for key in ("status", "blobsChecked", "blobsMissing", "blobsCorrupted")}
        self.check(run["status"] == "SUCCESS" and run["blobsMissing"] == run["blobsCorrupted"] == 0
            and run["blobsChecked"] == blob_count, "巡检成功，全部块已检查且无缺失或损坏")
        derived = self.work / "dst-data" / "derived"
        self.check(not any(path.is_file() for path in derived.rglob("*")),
            "恢复目录尚无源缩略图缓存")
        reindex = admin.json("POST", "/media/reindex", expected=202)["jobId"]
        result = admin.wait_job(reindex)
        self.check(result["scanned"] >= 1 and result["failed"] == 0, "媒体索引重建任务成功")

        def rebuilt_thumbnail():
            if not any(derived.rglob("*-256.jpg")):
                return False
            response = admin.thumbnail(self.asset)
            if response[0] == 404:
                return False
            headers, contents = admin.expect(response, 200, "恢复后 JPEG 缩略图")
            require(headers.get_content_type() == "image/jpeg" and contents.startswith(b"\xff\xd8"),
                    "恢复后缩略图必须为 JPEG")
            return True

        poll("重建 JPEG 缩略图", rebuilt_thumbnail)
        self.passed("JPEG 缩略图重建后返回 200 image/jpeg")

    def run(self):
        with self.phase("1. 打包与启动源实例"):
            self.prepare()
            admin = self.source()
        with self.phase("2. 上传样本、出站备份、停止源实例"):
            self.seed(admin)
            self.backup(admin)
            self.stop("src")
        rto_start = time.monotonic()
        self.report["recoveryStartedAt"] = utc_now()
        with self.phase("3a. 校验快照", "verify"):
            manifest, dump, blobs = verify_snapshot(self.target, self.report["snapshotId"])
            self.report.update(snapshotCreatedAt=manifest["createdAt"], dbBytes=manifest["dbBytes"],
                blobsVerified=len(blobs), blobBytes=sum(blob["sizeBytes"] for blob in manifest["blobs"]))
            self.check(self.pending_hash not in blobs, "快照不复制未发布的独有块")
            self.check(len(blobs) >= 5, "校验数据库压缩包与全部样本块")
        with self.phase("3b. 恢复文件块", "copyBlobs"):
            self.resources.new_source(self.work / "dst-data")
            copy_blobs(blobs, self.work / "dst-data")
            self.passed("复制全部文件块到空数据目录")
        with self.phase("3c. 导入数据库", "importDatabase"):
            self.restore_db(dump)
        with self.phase("4. 安全隔离、启动与验收", "startAndValidate"):
            self.quarantine()
            self.accept(self.preview(), len(blobs))
        elapsed = time.monotonic() - rto_start
        self.report.update(rtoSeconds=round(elapsed, 3), rtoWithin12h=elapsed <= RTO_LIMIT)
        self.check(self.report["rtoWithin12h"], "RTO ≤ 12 小时")

    def finish(self):
        status = 0
        try:
            self.run()
        except Exception as error:
            status = 1
            self.report.update(failedStage=self.stage, error=type(error).__name__)
            if not self.report["assertions"] or self.report["assertions"][-1]["status"] != "FAIL":
                self.report["assertions"].append({"name": self.stage, "status": "FAIL"})
        finally:
            for side in list(self.processes):
                self.stop(side)
        self.report["finishedAt"] = utc_now()
        self.report["status"] = "PASS" if status == 0 else "FAIL"
        self.report["summary"] = {label: sum(item["status"] == label for item in self.report["assertions"])
            for label in ("PASS", "FAIL")}
        return status


def isolated(args):
    live = args == ["--m6b"]
    safe(live or args in ([], ["--m6a"], ["--m6a", "--regression"]))
    if live:
        from m6b_acceptance import acceptance, check_environment
        shots = check_environment()
    clean_environment()
    signal.signal(signal.SIGINT, interrupt)
    signal.signal(signal.SIGTERM, interrupt)
    with Run() as run:
        run.postgres()

        def new_drill():
            os.environ.update(PNAS_DRILL_DB_CONTAINER=run.cid, PNAS_DRILL_SRC_PORT=str(port()),
                              PNAS_DRILL_DST_PORT=str(port()))
            return Drill(run)

        if live:
            if shots:
                os.environ["QA_SHOTS"] = shots
            return acceptance(new_drill)
        if args:
            from m6a_acceptance import acceptance
            return acceptance(new_drill, len(args) == 2)
        drill = new_drill()
        status = drill.finish()
    print(json.dumps(drill.report, ensure_ascii=False, indent=2))
    return status


if __name__ == "__main__":
    if sys.version_info < (3, 11):
        sys.exit("需要 Python 3.11+")
    args = sys.argv[2:]
    if len(args) == 4 and args[0] == "--restore-blobs":
        target, snapshot_id, destination = Path(args[1]), args[2], Path(args[3])
        try:
            require(not destination.resolve().is_relative_to(target.resolve()), "恢复数据目录必须独立于备份目标")
            manifest, _, blobs = verify_snapshot(target, snapshot_id)
            copy_blobs(blobs, destination)
            print(f"{snapshot_id}：已校验 {manifest['dbBytes']} 字节数据库压缩包，已校验并恢复 {len(blobs)} 个块")
        except (OSError, KeyError, ValueError, RuntimeError) as error:
            log(str(error))
            sys.exit(1)
    else:
        try:
            sys.exit(isolated(args))
        except Unsafe:
            log("拒绝非隔离输入或无法证明资源身份")
            sys.exit(2)
        except Exception as error:
            log(f"FAIL 隔离环境或用例异常：{type(error).__name__}")
            sys.exit(1)
PY
