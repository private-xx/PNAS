"""验收与恢复共用的一次性资源。没有连接已有库、复用目录或按名称删除的接口。"""
import contextlib
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import stat
import subprocess
import sys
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


@contextlib.contextmanager
def verified_io():
    try:
        yield
    except OSError:
        raise Unsafe() from None


def mount_id(fd):
    # Linux 同设备 bind mount 不能只靠 st_dev 或 is_mount 识别。
    if sys.platform == 'linux':
        data = Path(f'/proc/self/fdinfo/{fd}').read_bytes()
        match = re.search(rb'^mnt_id:\s*([0-9]+)$', data, re.M)
        safe(match)
        return match[1]
    safe(sys.platform == 'darwin')
    return os.fstatvfs(fd).f_fsid


@contextlib.contextmanager
def opened(path, *, parent=None, directory=True):
    flags = os.O_RDONLY | os.O_NOFOLLOW | (os.O_DIRECTORY if directory else os.O_NONBLOCK)
    fd = os.open(path, flags, dir_fd=parent)
    try:
        yield fd
    finally:
        os.close(fd)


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


class ProcessGroup(subprocess.Popen):
    """单线程验收的独立会话。先观察退出，最后一次组信号发完才允许回收首进程。"""

    def __init__(self, cmd, **options):
        safe(hasattr(os, 'WNOWAIT') and hasattr(os, 'waitid')
             and signal.getsignal(signal.SIGCHLD) == signal.SIG_DFL)
        super().__init__(cmd, start_new_session=True, **options)
        self.pgid = self.pid
        self.stopped = False

    def exited(self):
        # setsid 后首进程不能换组；未回收的直接子进程占住 PID，PGID 也不能复用。
        safe(self.returncode is None and self.pid == self.pgid > 1)
        try:
            status = os.waitid(os.P_PID, self.pid, os.WEXITED | os.WNOHANG | os.WNOWAIT)
        except OSError:
            raise Unsafe() from None
        safe(status is None or status.si_pid == self.pid)
        return status is not None

    def poll(self):
        if self.returncode is None and self.exited():
            self.stop()
        return self.returncode

    def wait(self, timeout=None):
        deadline = None if timeout is None else time.monotonic() + timeout
        while self.poll() is None:
            if deadline is not None and time.monotonic() >= deadline:
                raise subprocess.TimeoutExpired(self.args, timeout)
            time.sleep(0.02)
        return self.returncode

    def send_group(self, sig):
        exited = self.exited()
        if not exited:
            try:
                safe(os.getpgid(self.pid) == os.getsid(self.pid) == self.pgid)
            except ProcessLookupError:
                # Darwin 不再返回僵尸的 PGID；只接受仍归本进程等待的退出事件。
                safe(self.exited())
        try:
            os.killpg(self.pgid, sig)
        except (PermissionError, ProcessLookupError):
            # Darwin 仅余僵尸首进程时也会报 EPERM；回收后仍必须确认组消失。
            safe(exited or self.exited())

    def stop(self):
        if self.stopped:
            return
        with registering(), verified_io():
            safe(self.pid == self.pgid > 1)
            if self.returncode is None:
                self.send_group(signal.SIGTERM)
                deadline = time.monotonic() + 20
                while not self.exited() and time.monotonic() < deadline:
                    time.sleep(0.05)
                self.send_group(signal.SIGKILL)
                super().wait(timeout=5)
            # 首进程已回收：即使上次探测超时，重试也只允许信号 0。
            deadline = time.monotonic() + 5
            while True:
                try:
                    os.killpg(self.pgid, 0)
                except ProcessLookupError:
                    self.stopped = True
                    return
                except PermissionError:
                    # 孤儿被系统回收前也可能暂报 EPERM，不能当成已退出。
                    pass
                safe(time.monotonic() < deadline)
                time.sleep(0.02)


class Run:
    def __init__(self):
        self.token = secrets.token_hex(16)
        self.root = Path(tempfile.mkdtemp(prefix='pnas-m6a-', dir='/tmp')).resolve()
        self.marker = self.root / '.run'
        self.handles = contextlib.ExitStack()
        self.pins = {}
        with opened(self.root.parent) as parent:
            self.mount = mount_id(parent)
        self.pin(self.root)
        with self.marker.open('x') as stream:
            stream.write(self.token)
        self.pin(self.marker, directory=False)
        self.children = []
        self.sources = {}
        self.cid = None
        self.db_port = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    def pin(self, path, directory=True):
        # 保留登记对象句柄，避免删除再创建时复用 inode。
        safe(path not in self.pins)
        fd = self.handles.enter_context(opened(path, directory=directory))
        safe(mount_id(fd) == self.mount and not path.is_mount())
        self.pins[path] = fd

    def check_pin(self, path):
        attrs = path.lstat()
        safe(os.path.samestat(attrs, os.fstat(self.pins[path])) and path.resolve(strict=True) == path)
        directory = stat.S_ISDIR(attrs.st_mode)
        with opened(path, directory=directory) as fd:
            safe(os.path.samestat(attrs, os.fstat(fd)) and mount_id(fd) == self.mount and not path.is_mount())
            if not directory:
                expected = self.token.encode() if path == self.marker else b''
                safe(stat.S_ISREG(attrs.st_mode) and attrs.st_nlink == 1 and attrs.st_size == len(expected)
                     and os.pread(fd, len(expected) + 1, 0) == expected)

    def check_root(self):
        with verified_io():
            self.check_pin(self.root)
            self.check_pin(self.marker)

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
            child = ProcessGroup(cmd, **options)
            self.children.append(child)
        return child

    def command(self, cmd, **options):
        child = self.spawn(cmd, **options)
        out, _ = child.communicate()
        if child.returncode:
            raise subprocess.CalledProcessError(child.returncode, cmd, out)
        return out

    def stop(self, child):
        safe(any(child is registered for registered in self.children))
        child.stop()

    def tree(self, snapshot, remove=False):
        # 先完整预检，再仅通过已核验父目录句柄处理同一批条目。不跟随链接、
        # 不进入另一挂载，遍历失败也不能当成空目录。
        self.check_root()
        for root in self.sources:
            self.verify_source(root)

        def visit(parent, path):
            def current():
                return os.stat(path.name, dir_fd=parent, follow_symlinks=False)

            attrs = current()
            directory = stat.S_ISDIR(attrs.st_mode)
            safe(directory or stat.S_ISREG(attrs.st_mode))
            if remove:
                safe(path in snapshot and os.path.samestat(snapshot.pop(path), attrs))
            else:
                snapshot[path] = attrs
            if path in self.pins:
                safe(os.path.samestat(os.fstat(self.pins[path]), attrs))
            with opened(path.name, parent=parent, directory=directory) as fd:
                safe(os.path.samestat(os.fstat(fd), attrs) and mount_id(fd) == self.mount)
                if directory:
                    safe(not path.is_mount())
                    for name in sorted(os.listdir(fd), key=lambda n: n == '.run'):
                        visit(fd, path / name)
                if remove:
                    safe(os.path.samestat(current(), attrs))
                    (os.rmdir if directory else os.unlink)(path.name, dir_fd=parent)

        with opened(self.root.parent) as parent:
            visit(parent, self.root)
        safe(not snapshot if remove else self.pins.keys() <= snapshot.keys())

    def close(self):
        with registering(), verified_io():
            failed = False
            for child in reversed(self.children):
                try:
                    self.stop(child)
                except (Unsafe, OSError, subprocess.TimeoutExpired):
                    failed = True
            # 一个组无法确权或超时，不阻断其他组退场，但禁止删除容器和目录。
            safe(not failed)
            snapshot = {}
            self.tree(snapshot)
            if self.cid:
                self.verify(False)
                self.docker('rm', '-fv', self.cid)
                self.cid = None
            self.tree(snapshot, remove=True)
            self.handles.close()

    def new_source(self, root):
        self.check_root()
        with verified_io(), registering():
            safe(root.is_relative_to(self.root) and root.resolve() == root and root not in self.sources)
            with opened(root.parent) as parent:
                safe(mount_id(parent) == self.mount)
                os.mkdir(root.name, dir_fd=parent)
            self.sources[root] = [root]
            self.pin(root)

    def verify_source(self, root):
        self.check_root()
        safe(root in self.sources)
        with verified_io():
            for path in self.sources[root]:
                safe(path in self.pins)
                self.check_pin(path)

    def binding(self, root):
        # 只接受本轮离线源目录，不从已有标识推断绑定。
        self.verify_source(root)
        safe(self.sources[root] == [root])
        uid = uuid.uuid4()
        marker = root / f'.pnas-source-{uid}'
        paths = [root, marker, root / 'blobs', root / 'derived', root / 'derived/thumbs']
        with verified_io(), registering():
            self.sources[root] = paths
            for path in paths[2:]:
                path.mkdir(exist_ok=True)
                self.pin(path)
            with marker.open('xb'):
                pass
            self.pin(marker, directory=False)
        self.verify_source(root)
        attrs = [p.lstat() for p in paths]
        safe(stat.S_ISREG(attrs[1].st_mode) and attrs[1].st_nlink == 1 and attrs[1].st_size == 0
             and all(a.st_dev == attrs[0].st_dev for a in attrs))
        values = ','.join(str(a.st_ino) for a in attrs)
        return f"INSERT INTO gc_source VALUES(true,'{uid}',{attrs[0].st_dev},{values}) RETURNING source_id"
