"""验收与恢复共用的一次性资源。没有连接已有库、复用目录或按名称删除的接口。"""
import contextlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import socket
import stat
import subprocess
import tempfile
import time
import uuid

IMAGE = 'postgres:16-alpine'
LABEL = 'pnas.m6a.run'


class Unsafe(SystemExit):
    def __init__(self):
        super().__init__(2)


def safe(condition):
    if not condition:
        raise Unsafe()


def clean_environment():
    forbidden = ('PNAS_', 'SPRING_', 'SERVER_', 'MANAGEMENT_', 'DOCKER_', 'PG', 'POSTGRES',
                 'DB_', 'DATABASE_', 'JDBC_', 'DATASOURCE_', 'BACKUP_', 'DATA_', 'BASE_',
                 'WEBHOOK_', 'HTTP_REDIRECT_', 'ADMIN_', 'AGENT_', 'M6A_', 'STORAGE_',
                 'OUTBOUND_', 'SOURCE_', 'TARGET_', 'RESTORE_', 'DRILL_', 'API_BASE', 'TESTCONTAINERS_')
    safe(not any(k.upper().startswith(forbidden) or k.upper() in {
        'BASE', 'DB', 'DATABASE', 'PORT', 'BACKEND_RESTART_SCRIPT', 'CURL_INSECURE', 'JDBC_URL',
        'DATA', 'BACKUP', 'API', 'CONTAINER', 'BACKEND_URL', 'RUN_ID', 'RUN_MARKER',
        'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'SPRING_APPLICATION_JSON'
    } for k in os.environ))
    keep = {k: os.environ[k] for k in ('PATH', 'JAVA_HOME') if k in os.environ}
    os.environ.clear()
    os.environ.update(keep, LANG='en_US.UTF-8', NO_PROXY='*', DOCKER_HOST='unix:///var/run/docker.sock')
    os.umask(0o077)


def interrupt(*_):
    raise InterruptedError('验收中断')


@contextlib.contextmanager
def registering():
    # 不能在创建成功和登记 ID 之间丢失资源；不让子进程继承屏蔽信号的 mask。
    pending = []
    handlers = {s: signal.signal(s, lambda *_: pending.append(True)) for s in (signal.SIGINT, signal.SIGTERM)}
    try:
        yield
    finally:
        for s, handler in handlers.items():
            signal.signal(s, handler)
    if pending:
        interrupt()


def port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


class Run:
    def __init__(self):
        self.token = secrets.token_hex(16)
        self.root = Path(tempfile.mkdtemp(prefix='pnas-m6a-', dir='/tmp')).resolve()
        self.identity = self.root.lstat()
        self.marker = self.root / '.run'
        with self.marker.open('x') as stream:
            stream.write(self.token)
        self.children = []
        self.sources = {}
        self.cid = None
        self.db_port = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    def check_root(self):
        try:
            safe(os.path.samestat(self.identity, self.root.lstat()) and self.root.resolve() == self.root
                 and stat.S_ISREG(self.marker.lstat().st_mode) and self.marker.lstat().st_nlink == 1
                 and self.marker.read_text() == self.token)
        except OSError:
            raise Unsafe() from None

    def docker(self, *args, **kwargs):
        self.check_root()
        return subprocess.run(['docker', *args], text=True, capture_output=True, check=True, **kwargs).stdout.strip()

    def verify(self, running=True):
        safe(self.cid and re.fullmatch('[0-9a-f]{64}', self.cid))
        obj, = json.loads(self.docker('container', 'inspect', self.cid))
        safe(obj['Id'] == self.cid and (obj['Config'].get('Labels') or {}).get(LABEL) == self.token
             and obj['Config']['Image'] == IMAGE and obj['Name'] == '/pnas-' + self.token)
        if running:
            mapping, = obj['NetworkSettings']['Ports']['5432/tcp']
            safe(obj['State']['Running'] and mapping['HostIp'] == '127.0.0.1'
                 and int(mapping['HostPort']) not in (5432, 8080)
                 and self.db_port in (None, int(mapping['HostPort'])))
            self.db_port = int(mapping['HostPort'])

    def postgres(self):
        self.check_root()
        os.environ.update(HOME=str(self.root), TMPDIR=str(self.root))
        tempfile.tempdir = str(self.root)
        self.password = secrets.token_hex(24)
        self.user = 't9_' + secrets.token_hex(8)
        with registering():
            self.cid = self.docker('create', '--pull=never', '--name', 'pnas-' + self.token,
                '--label', LABEL + '=' + self.token, '-p', '127.0.0.1::5432',
                '--tmpfs', '/var/lib/postgresql/data', '-e', 'POSTGRES_USER', '-e', 'POSTGRES_PASSWORD',
                IMAGE, env=dict(os.environ, POSTGRES_USER=self.user, POSTGRES_PASSWORD=self.password))
        self.verify(False)
        self.docker('start', self.cid)
        self.verify()
        for _ in range(60):
            try:
                version = self.docker('exec', '-e', 'PGPASSWORD', self.cid, 'psql', '-XqAt', '-h', '127.0.0.1',
                    '-U', self.user, '-d', 'postgres', '-c', 'show server_version_num',
                    env=dict(os.environ, PGPASSWORD=self.password))
                safe(version.startswith('16'))
                return
            except subprocess.CalledProcessError:
                time.sleep(0.5)
        raise RuntimeError('PostgreSQL 未就绪')

    def spawn(self, cmd, **options):
        self.check_root()
        with registering():
            child = subprocess.Popen(cmd, start_new_session=True, **options)
            self.children.append(child)
        return child

    def command(self, cmd, **options):
        child = self.spawn(cmd, **options)
        out, _ = child.communicate()
        if child.returncode:
            raise subprocess.CalledProcessError(child.returncode, cmd, out)
        return out

    def stop(self, child):
        safe(child in self.children)
        if child.poll() is None:
            safe(os.getpgid(child.pid) == child.pid)
            os.killpg(child.pid, signal.SIGTERM)
            try:
                child.wait(timeout=20)
            except subprocess.TimeoutExpired:
                os.killpg(child.pid, signal.SIGKILL)
                child.wait()

    def close(self):
        with registering():
            for child in reversed(self.children):
                self.stop(child)
            self.check_root()
            if self.cid:
                self.verify(False)
                self.docker('rm', '-fv', self.cid)
            self.check_root()
            shutil.rmtree(self.root)

    def new_source(self, root):
        self.check_root()
        safe(root.is_relative_to(self.root) and root.resolve() == root)
        root.mkdir()
        self.sources[root] = root.lstat()

    def verify_source(self, root):
        self.check_root()
        safe(root in self.sources and root.resolve() == root and os.path.samestat(root.lstat(), self.sources[root]))

    def binding(self, root):
        # 只接受本轮离线源目录，不从已有标识推断绑定。
        self.verify_source(root)
        uid = uuid.uuid4()
        marker = root / f'.pnas-source-{uid}'
        paths = [root, marker, root / 'blobs', root / 'derived', root / 'derived/thumbs']
        for path in paths[2:]:
            path.mkdir(exist_ok=True)
            safe(stat.S_ISDIR(path.lstat().st_mode) and not path.is_mount())
        with marker.open('xb'):
            pass
        attrs = [p.lstat() for p in paths]
        safe(stat.S_ISREG(attrs[1].st_mode) and attrs[1].st_nlink == 1 and attrs[1].st_size == 0
             and all(a.st_dev == attrs[0].st_dev for a in attrs))
        values = ','.join(str(a.st_ino) for a in attrs)
        return f"INSERT INTO gc_source VALUES(true,'{uid}',{attrs[0].st_dev},{values}) RETURNING source_id"
