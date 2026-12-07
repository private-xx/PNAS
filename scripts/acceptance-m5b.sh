#!/usr/bin/env bash
# 在隔离验收实例运行。每轮创建独立用户及媒体，结束后清理本地 Cookie 与接收端。
# BASE_URL 默认 http://127.0.0.1:8080。自签 TLS 可设 CURL_INSECURE=1。
# HTTPS 自动断言 HSTS 与 Secure Cookie，也可显式设 EXPECT_TLS=1。
# HTTP_REDIRECT_URL 可指定需返回 301 的 HTTP 入口。
# WEBHOOK_RECEIVER_URL 可指定 http://127.0.0.1:<空闲端口>/ok，由脚本启动接收端。
# 使用外部接收端时同时设 WEBHOOK_RECEIVER_LOG，见 receive_webhooks 的记录格式。
# EXPECT_SSRF_BLOCK 默认在未指定接收端时为 1，可显式覆盖。
# BACKEND_RESTART_SCRIPT 可指定一个在同库重启服务并等待就绪的可执行文件。
# 前置 curl、python3、任务调度器，默认管理员 admin/admin-secret。
set -euo pipefail

for bin in curl python3; do
  if ! command -v "$bin" >/dev/null 2>&1; then
    printf '找不到可执行文件 %s\nPASS=0 FAIL=1\n' "$bin" >&2
    exit 1
  fi
done

exec python3 -u - <<'PY'
from base64 import b64decode, b64encode
from contextlib import contextmanager
from email.parser import BytesHeaderParser
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from urllib.parse import urlsplit
from uuid import uuid4
import hashlib
import hmac
import ipaddress
import json
import os
import signal
import subprocess
import tempfile
import time

BASE = os.environ.get("BASE_URL", "http://127.0.0.1:8080").rstrip("/")
EXPECT_TLS = os.environ.get("EXPECT_TLS") == "1" or urlsplit(BASE).scheme == "https"
REDIRECT = os.environ.get("HTTP_REDIRECT_URL")
RECEIVER = os.environ.get("WEBHOOK_RECEIVER_URL")
EXPECT_SSRF_BLOCK = os.environ.get("EXPECT_SSRF_BLOCK", "0" if RECEIVER else "1") == "1"
RESTART = os.environ.get("BACKEND_RESTART_SCRIPT")
WEBHOOK = "/admin/settings/webhook"
SESSION = "/auth/session"
SECRET = uuid4().hex
TAG = "m5b-" + uuid4().hex[:12]
ADMIN_USER = os.environ.get("ADMIN_USERNAME", "admin")
ADMIN_PASSWORD = os.environ.get("ADMIN_PASSWORD", "admin-secret")
PASSWORD = uuid4().hex

# ImageIO 生成的 16×16 JPEG。上传时分别带不同的源文件日期。
PHOTO = b64decode(
    "/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRof"
    "Hh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwh"
    "MjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAAR"
    "CAAQABADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAA"
    "AgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkK"
    "FhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWG"
    "h4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl"
    "5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREA"
    "AgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYk"
    "NOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOE"
    "hYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk"
    "5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDwABdhJJ3ZGBjjHOefypKKKAP/2Q=="
)
passed = 0
http_statuses = []


class AcceptanceFailure(Exception):
    pass


def check(label, actual, expected=True):
    global passed
    if actual != expected:
        raise AcceptanceFailure(f"{label}（期望 {expected!r}，实际 {actual!r}）")
    print(f"  ✅ {label}")
    passed += 1


def wait_for(label, seconds, poll):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = poll()
        if result is not None:
            check(label, True)
            return result
        time.sleep(0.5)
    raise AcceptanceFailure(f"{label}：{seconds} 秒内未完成")


class Client:
    def __init__(self, work, user_agent=None):
        self.headers_file = work / "headers"
        self.body_file = work / "body"
        self.jar = work / f"{uuid4().hex}.cookie" if user_agent else None
        self.user_agent = user_agent
        self.csrf = ""

    def request(self, path, label, expected=200, *, method="GET", payload=None, body=None,
                headers=None, absolute_url=None):
        curl = ["curl", "--disable", "--silent", "--show-error", "--max-time", "20",
                "--request", method, "--dump-header", str(self.headers_file),
                "--output", str(self.body_file), "--write-out", "%{http_code}"]
        if os.environ.get("CURL_INSECURE") == "1":
            curl.append("-k")
        if self.jar:
            curl += ["--cookie", str(self.jar), "--cookie-jar", str(self.jar),
                     "--user-agent", self.user_agent]
        headers = dict(headers or {})
        if method != "GET" and self.csrf:
            headers["X-CSRF"] = self.csrf
        if payload is not None:
            headers["Content-Type"] = "application/json"
            body = json.dumps(payload).encode()
        for name, value in headers.items():
            curl += ["--header", f"{name}: {value}"]
        if body is not None:
            curl += ["--data-binary", "@-"]
        curl += ["--url", absolute_url if absolute_url else BASE + path]
        result = subprocess.run(curl, input=body, capture_output=True)
        if result.returncode:
            raise AcceptanceFailure(f"{label or path}：{result.stderr.decode(errors='replace').strip()}")
        status = int(result.stdout)
        http_statuses.append(status)
        statuses = (expected,) if isinstance(expected, int) else expected
        if status not in statuses:
            raise AcceptanceFailure(f"{label or path}（期望 HTTP {expected}，实际 HTTP {status}）")
        raw_headers = self.headers_file.read_bytes().strip().split(b"\r\n\r\n")[-1]
        reply_headers = BytesHeaderParser().parsebytes(raw_headers.partition(b"\r\n")[2])
        content = self.body_file.read_bytes()
        if reply_headers.get_content_type() == "application/json" and SECRET.encode() in content:
            raise AcceptanceFailure(f"{label or path}：JSON 响应泄露 Webhook 测试密钥")
        if label:
            check(f"{label} HTTP {status}", True)
        return reply_headers, content

    def data(self, path, label=None, expected=200, **kwargs):
        _, content = self.request("/api/v1" + path, label, expected, **kwargs)
        try:
            return json.loads(content)
        except ValueError as error:
            raise AcceptanceFailure(f"{label or path}：无法解析 JSON 响应") from error

    def login(self, username, password, label, expected=200):
        reply_headers, content = self.request("/api/v1/auth/login", label, expected, method="POST",
                                              payload={"username": username, "password": password})
        if expected == 200:
            self.csrf = reply_headers.get("X-CSRF-Token", "")
            check(f"{label}返回 CSRF", bool(self.csrf))
        return reply_headers, json.loads(content)


def security_headers(headers, label):
    for name, expected in {"Content-Security-Policy": None, "X-Frame-Options": "DENY",
                           "X-Content-Type-Options": "nosniff", "Referrer-Policy": None,
                           "Permissions-Policy": None}.items():
        values = headers.get_all(name, [])
        check(f"{label} {name}", values if expected else len([v for v in values if v.strip()]),
              [expected] if expected else 1)
    check(f"{label} HSTS", bool(headers.get("Strict-Transport-Security")), EXPECT_TLS)


def entrypoint(admin, public):
    print("[E2] 安全响应头与 TLS 入口")
    headers, _ = admin.login(ADMIN_USER, ADMIN_PASSWORD, "管理员登录")
    if EXPECT_TLS:
        cookies = SimpleCookie()
        for line in headers.get_all("Set-Cookie", []):
            cookies.load(line)
        session = cookies["PNAS_SESSION"]
        csrf = cookies["PNAS_CSRF"]
        check("TLS 会话 Cookie 带 Secure、HttpOnly、SameSite=Lax",
              bool(session["secure"] and session["httponly"] and session["samesite"] == "Lax"))
        check("TLS CSRF Cookie 带 Secure、SameSite=Lax 且前端可读",
              bool(csrf["secure"] and csrf["samesite"] == "Lax" and not csrf["httponly"]))
        headers, body = public.request("/", "TLS SPA 首页")
        security_headers(headers, "TLS SPA")
        check("首页返回 HTML", headers.get_content_type(), "text/html")
        check("SPA 首页包含入口脚本", b"<script" in body)
    headers, _ = admin.request("/api/v1" + SESSION, "已鉴权 API")
    security_headers(headers, "API 200")
    headers, _ = public.request("/api/v1/auth/sessions", "未鉴权 API", 401)
    security_headers(headers, "API 401")
    if REDIRECT:
        headers, _ = public.request("/", "HTTP 入口重定向", 301, absolute_url=REDIRECT)
        location = urlsplit(headers.get("Location", ""))
        check("Location 指向 HTTPS", bool(location.scheme == "https" and location.hostname))


def create_member(admin, suffix):
    username = f"{TAG}-{suffix}"
    created = admin.data("/users", f"创建测试成员 {suffix}", method="POST",
                         payload={"username": username, "displayName": username, "password": PASSWORD})
    check(f"{suffix} 角色为 MEMBER", created["role"], "MEMBER")
    return created


def account_and_sessions(work, admin, public):
    print("[E1] 登录保护、个人会话与管理员权限")
    locked = create_member(admin, "locked")
    for attempt in range(1, 6):
        public.login(locked["username"], "invalid-password", f"错误密码第 {attempt} 次", 401)
    _, error = public.login(locked["username"], PASSWORD, "第 6 次使用正确密码仍被锁定", 429)
    check("锁定错误码", error.get("code"), "account_locked")
    check("锁定响应提示稍后重试", "稍后重试" in error.get("message", ""))
    if RESTART:
        subprocess.run([RESTART], check=True, timeout=120)
        _, error = public.login(locked["username"], PASSWORD, "后端重启后账号仍被锁定", 429)
        check("重启后锁定错误码", error.get("code"), "account_locked")

    user = create_member(admin, "member")
    member, other, spare = [Client(work, f"{TAG}/{label}") for label in ("current", "other", "spare")]
    for client, label in [(member, "成员首个会话"), (other, "成员独立会话")]:
        client.login(user["username"], PASSWORD, label)
    first = member.data("/auth/sessions", "首个 Cookie 读取活跃会话")
    second = other.data("/auth/sessions", "独立 Cookie 读取活跃会话")
    check("两个 Cookie 均看到恰好两条会话", (len(first), len(second)), (2, 2))
    check("首个 Cookie 只标记自身为 current",
          {row["userAgent"]: row["current"] for row in first},
          {member.user_agent: True, other.user_agent: False})
    check("独立 Cookie 切换 current 标记且会话 ID 一致",
          {row["id"]: row["current"] for row in second},
          {row["id"]: not row["current"] for row in first})
    for row in first:
        ipaddress.ip_address(row["clientIp"])
        check("会话记录来源 IP、User-Agent 和最后访问时间",
              bool(row["clientIp"] and row["userAgent"] and row["lastSeenAt"]))

    admin_sessions = admin.data("/auth/sessions", "管理员读取自身会话")
    admin_session = next(row["id"] for row in admin_sessions if row["current"])
    member.request(f"/api/v1/auth/sessions/{admin_session}", "成员跨用户吊销返回 404", 404, method="DELETE")
    admin.request("/api/v1" + SESSION, "跨用户请求后管理员会话仍有效")
    other_id = next(row["id"] for row in first if not row["current"])
    member.request(f"/api/v1/auth/sessions/{other_id}", "成员吊销自己的另一会话", 204, method="DELETE")
    other.request("/api/v1" + SESSION, "被吊销 Cookie 立即失效", 401)
    spare.login(user["username"], PASSWORD, "成员创建新会话")
    result = member.data("/auth/sessions/revoke-others", "注销其他会话", method="POST")
    check("注销其他会话计数至少为 1", result["revoked"] >= 1)
    spare.request("/api/v1" + SESSION, "注销后的新会话立即失效", 401)
    member.request("/api/v1" + SESSION, "注销其他会话保留当前会话")

    status_path = f"/api/v1/users/{user['id']}/status"
    disable = {"status": "DISABLED"}
    member.request("/api/v1/users", "成员不能列出用户", 403)
    member.request(status_path, "成员不能更新用户状态", 403, method="PATCH", payload=disable)
    member.request("/api/v1" + WEBHOOK, "成员不能读取 Webhook 设置", 403)
    member.request("/api/v1" + WEBHOOK, "成员不能修改 Webhook 设置", 403, method="PUT",
                   payload={"enabled": False, "url": ""})
    users = {row["username"]: row for row in admin.data("/users", "管理员列出用户")}
    check("用户列表显示有效成员和活跃会话数",
          (users[user["username"]]["status"], users[user["username"]]["activeSessionCount"]), ("ACTIVE", 1))
    admin_id = users[ADMIN_USER]["id"]
    admin.request(f"/api/v1/users/{admin_id}/status", "管理员不能禁用自己", (400, 409),
                  method="PATCH", payload=disable)

    device = member.data("/devices", "以成员身份签发设备 PAT", method="POST",
                         payload={"name": TAG, "platform": "OTHER"})
    pat = {"Authorization": "Bearer " + device["token"]}
    manifest = f"/api/v1/backup/manifest?deviceId={device['device']['id']}"
    public.request(manifest, "成员设备 PAT 可读取备份清单", headers=pat)
    admin.request(status_path, "管理员禁用成员", 204, method="PATCH", payload=disable)
    member.request("/api/v1" + SESSION, "禁用后原 Cookie 立即失效", 401)
    public.request(manifest, "禁用后原设备 PAT 立即失效", 401, headers=pat)
    public.login(user["username"], PASSWORD, "禁用后正确密码仍被拒绝", 403)
    admin.request(status_path, "管理员恢复成员", 204, method="PATCH", payload={"status": "ACTIVE"})
    member.login(user["username"], PASSWORD, "恢复后成员重新登录")
    public.request(manifest, "恢复成员后原 PAT 仍失效", 401, headers=pat)
    result = admin.data(f"/users/{user['id']}/revoke-sessions", "管理员强制下线", method="POST")
    check("管理员强制下线计数至少为 1", result["revoked"] >= 1)
    member.request("/api/v1" + SESSION, "管理员强制下线后 Cookie 立即失效", 401)
    member.login(user["username"], PASSWORD, "为 ACL 验收重新登录")
    return member, user, locked


@contextmanager
def receive_webhooks(url):
    # 外部接收端可逐行写入 JSON：path、headers（字典）、body（原始字节的 Base64）。
    captured = os.environ.get("WEBHOOK_RECEIVER_LOG")
    if captured:
        def read_log():
            with Path(captured).open() as source:
                lines = source.read().splitlines(keepends=True)
            return [json.loads(line) for line in lines if line.endswith("\n")]
        yield read_log
        return

    address = urlsplit(url)
    if address.scheme != "http" or address.hostname != "127.0.0.1" or not address.port:
        raise AcceptanceFailure("内置接收端需使用 http://127.0.0.1:<端口>/ok")
    records = []

    class Receiver(BaseHTTPRequestHandler):
        def do_POST(self):
            raw = self.rfile.read(int(self.headers["Content-Length"]))
            records.append({"path": self.path, "headers": dict(self.headers),
                            "body": b64encode(raw).decode()})
            status = {address.path: 200, "/fail": 500, "/redirect": 302}.get(self.path, 404)
            self.send_response(status)
            if status == 302:
                self.send_header("Location", url)
            self.end_headers()

        def log_message(self, *args):
            pass

    if not address.path or address.path in ("/fail", "/redirect") or address.query or address.fragment:
        raise AcceptanceFailure("内置接收端需指定成功路径（例如 /ok）")
    with ThreadingHTTPServer((address.hostname, address.port), Receiver) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield lambda: list(records)
        finally:
            server.shutdown()
            thread.join()


def verify_delivery(label, received, start, url, event, marker=None):
    path = urlsplit(url).path

    def poll():
        for row in received()[start:]:
            raw = b64decode(row["body"])
            data = json.loads(raw)
            if row["path"] == path and data.get("event") == event and (marker is None or marker in data["body"]):
                return row, raw, data
        return None

    row, raw, data = wait_for(f"{label}到达接收端", 25, poll)
    headers = {name.lower(): value for name, value in row["headers"].items()}
    timestamp = headers.get("x-pnas-timestamp", "")
    check(f"{label}包含 Unix 时间戳与事件头",
          timestamp.isascii() and timestamp.isdecimal() and headers.get("x-pnas-event") == event)
    signature = "sha256=" + hmac.new(SECRET.encode(), timestamp.encode() + b"." + raw, hashlib.sha256).hexdigest()
    check(f"{label}原始正文通过 HMAC-SHA256",
          hmac.compare_digest(signature, headers.get("x-pnas-signature", "")))
    return data


def emit_admin_alert(admin, public, label, devices):
    # 管理员自己的 Agent 备份进入 FAILED 时，业务记录与站内通知正常提交，并触发 Webhook。
    marker = f"{TAG}-{label}"
    device = admin.data("/devices", f"{label}建立管理员备份设备", method="POST",
                        payload={"name": marker, "platform": "OTHER"})
    device_id = device["device"]["id"]
    devices.append(device_id)
    pat = {"Authorization": "Bearer " + device["token"]}
    run = public.data("/backup/runs", f"{label}开始 Agent 备份", method="POST", headers=pat,
                      payload={"deviceId": device_id, "mode": "MANUAL"})
    result = public.data(f"/backup/runs/{run['id']}", f"{label}提交实际备份失败记录", method="PATCH",
                         headers=pat, payload={"status": "FAILED", "filesSeen": 1, "filesFailed": 1,
                                               "error": marker})
    check(f"{label}主业务持久化 FAILED", result["status"], "FAILED")
    page = admin.data("/notifications", f"{label}读取管理员站内告警")
    notification = next(row for row in page["items"] if marker in row["body"])
    check(f"{label}站内告警类型", notification["category"], "AGENT_BACKUP_FAILED")
    return marker, notification["id"]


def webhook(admin, public):
    print("[E3] Webhook 设置、SSRF、签名与故障隔离")
    before = admin.data(WEBHOOK, "读取 Webhook 开关")
    if EXPECT_SSRF_BLOCK:
        check("Webhook 默认禁止私有地址", before["allowPrivateAddresses"], False)
        for host in ("127.0.0.1", "localhost"):
            rejected = admin.data(WEBHOOK, f"拒绝 {host} 环回地址", 400, method="PUT",
                                  payload={"enabled": True, "url": f"http://{host}:9/hook"})
            check(f"{host} 因解析到受限地址被拒绝", "受限地址" in rejected["message"])
    restore = {key: before[key] for key in ("enabled", "url", "minLevel")}
    devices = []
    if RECEIVER:
        check("回调实例显式允许私有地址", before["allowPrivateAddresses"])
        check("回调实例未配置原有密钥", before["hasSecret"], False)
        restore["secret"] = ""
    try:
        if not RECEIVER:
            admin.data(WEBHOOK, "保存停用配置供审计", method="PUT", payload={"enabled": False, "url": ""})
            admin.data(WEBHOOK + "/test", "未配置 URL 的测试请求记录审计", 400, method="POST")
            print("  跳过真实 Webhook 投递（未设置 WEBHOOK_RECEIVER_URL）")
            return

        with receive_webhooks(RECEIVER) as received:
            start = len(received())
            config = {"enabled": True, "url": RECEIVER, "secret": SECRET, "minLevel": "INFO"}
            for view in (admin.data(WEBHOOK, "保存启用配置", method="PUT", payload=config),
                         admin.data(WEBHOOK, "读取已保存配置")):
                check("配置回显包含 hasSecret，省略 secret 字段",
                      (view["enabled"], view["url"], view["hasSecret"], "secret" in view),
                      (True, RECEIVER, True, False))

            result = admin.data(WEBHOOK + "/test", "发送 Webhook 测试", method="POST")
            check("正常接收端投递结果", (result["ok"], result["statusCode"]), (True, 200))
            verify_delivery("测试回调", received, start, RECEIVER, "test")
            marker, notification_id = emit_admin_alert(admin, public, "ok", devices)
            delivered = verify_delivery("异步业务告警", received, start, RECEIVER, "notification", marker)
            check("业务回调匹配站内告警",
                  (delivered["id"], delivered["category"], delivered["level"]),
                  (notification_id, "AGENT_BACKUP_FAILED", "WARN"))

            # 失败及重定向路径沿用接收端同一源，更新 URL 时保留此前保存的密钥。
            for path, status in (("/redirect", 302), ("/fail", 500)):
                url = urlsplit(RECEIVER)._replace(path=path, query="", fragment="").geturl()
                admin.data(WEBHOOK, f"将接收端切换至 {path}", method="PUT",
                           payload={"enabled": True, "url": url})
                start = len(received())
                result = admin.data(WEBHOOK + "/test", f"接收端 {status} 时测试 API 正常响应", method="POST")
                check(f"测试结果报告接收端 {status}", (result["ok"], result["statusCode"]), (False, status))
                verify_delivery(f"{path} 测试回调", received, start, url, "test")
                if status == 302:
                    check("投递端没有跟随重定向", len(received()[start:]), 1)
                else:
                    marker, notification_id = emit_admin_alert(admin, public, "fail", devices)
                    delivered = verify_delivery("故障接收端的异步告警", received, start, url, "notification", marker)
                    check("故障接收端告警仍匹配已提交的站内通知", delivered["id"], notification_id)
    finally:
        admin.data(WEBHOOK, "恢复原 Webhook 设置", method="PUT", payload=restore)
        for device_id in devices:
            admin.request(f"/api/v1/devices/{device_id}", "吊销临时管理员设备", 204, method="DELETE")


def upload(admin, directory, name, month):
    path = "/uploads"
    session = admin.data(path, f"创建 {name} 上传会话", method="POST", payload={
        "destParentId": directory, "filename": name, "size": len(PHOTO),
        "sourceMtime": f"2038-{month:02d}-15T12:00:00Z",
    })
    path += "/" + session["uploadId"]
    admin.request(f"/api/v1{path}/chunks/0", f"上传 {name} JPEG", 204,
                  method="PUT", body=PHOTO, headers={"Content-Type": "application/octet-stream",
                                                     "X-Sha256": hashlib.sha256(PHOTO).hexdigest()})
    return admin.data(path + "/complete", f"完成 {name} 上传", method="POST")["nodeId"]


def timeline(admin, member, user):
    print("[E4] R31 时间线、桶计数与媒体单条 ACL")
    items_path = "/media/timeline?limit=200&kind=IMAGE"
    buckets_path = "/media/timeline/buckets?year=2038&kind=IMAGE"
    check("新成员无本年度测试月桶", member.data(buckets_path), [])

    def directory(parent, name):
        return admin.data("/nodes", f"创建目录 {name}", method="POST",
                          payload={"parentId": parent, "name": name})["id"]

    sandbox = directory(None, TAG)
    root = directory(sandbox, "r31_root")
    dirs = {name: directory(root, name) for name in ("allowed", "denied", "cut_inherit")}
    nodes = {name: upload(admin, node, f"{name}-{TAG}.jpg", month)
             for month, (name, node) in enumerate(dirs.items(), start=4)}

    def indexed():
        rows = {row["nodeId"]: row for row in admin.data(items_path)}
        assets = {name: rows[node] for name, node in nodes.items() if node in rows}
        if len(assets) == len(nodes) and all(row["thumbStatus"] == "READY" for row in assets.values()):
            return assets
        return None

    assets = wait_for("三张 JPEG 完成 media.scan 与缩略图", 90, indexed)
    check("三个样本落在预期的不同月份",
          [row["takenAt"][:7] for row in assets.values()], ["2038-04", "2038-05", "2038-06"])
    group = admin.data("/groups", "建立 R31 测试组", method="POST", payload={"name": TAG})["id"]
    admin.data(f"/groups/{group}/members", "把成员加入测试组", method="POST", payload={"userId": user["id"]})

    def acl(node, label, *entries):
        admin.data(f"/nodes/{node}/acl", label, method="PUT", payload=[
            {"principalType": kind, "principalId": principal, "perms": perms, "inherit": inherit}
            for kind, principal, perms, inherit in entries
        ])

    acl(root, "根目录授予用户继承读取", ("USER", user["id"], "r", True))
    acl(dirs["denied"], "拒绝目录显式 DENY", ("USER", user["id"], "-", True))
    # inherit=false 仅作用于当前 ACL 条目。对子文件，最近的组写权限覆盖祖先读权限。
    acl(dirs["cut_inherit"], "截断目录读权限向下继承",
        ("USER", user["id"], "r", False), ("GROUP", group, "w", True))

    def check_acl(label):
        for name, asset in assets.items():
            member.request(f"/api/v1/media/assets/{asset['assetId']}", f"{label}读取 {name}",
                           200 if name == "allowed" else 404)
        visible = member.data(items_path, f"{label}读取时间线列表")
        check(f"{label}时间线只返回 allowed",
              [row["assetId"] for row in visible], [assets["allowed"]["assetId"]])
        check(f"{label}月桶只统计 allowed", member.data(buckets_path), [{"period": "2038-04", "count": 1}])

    check_acl("用户授权")
    acl(root, "根目录切换为组继承读取", ("GROUP", group, "r", True))
    check_acl("组授权")
    headers, content = member.request(f"/api/v1/media/assets/{assets['allowed']['assetId']}/content",
                                      "媒体内容支持 Range", 206, headers={"Range": "bytes=0-15"})
    check("媒体 Range 响应返回原始 JPEG 前 16 字节",
          (headers.get("Content-Range"), content == PHOTO[:16]), (f"bytes 0-15/{len(PHOTO)}", True))


def audit(admin, user, locked):
    print("[E5] 审计与 HTTP 500 核查")
    events = admin.data("/audit?limit=200", "读取审计事件")["items"]
    expected = {
        "SESSION_REVOKE": lambda row: row["actorId"] == user["id"],
        "SESSION_REVOKE_OTHERS": lambda row: row["actorId"] == user["id"],
        "USER_STATUS_UPDATE": lambda row: row["resourceId"] == user["id"],
        "ADMIN_SESSION_REVOKE": lambda row: row["resourceId"] == user["id"],
        "WEBHOOK_SETTINGS_UPDATE": lambda row: row["resourceId"] == "notify.webhook",
        "WEBHOOK_TEST": lambda row: row["resourceId"] == "notify.webhook",
        "AUTH_LOGIN_FAILED": lambda row: row["resourceId"] == locked["username"]
        and row["detail"]["reason"] == "ACCOUNT_LOCKED",
    }
    for action, matches in expected.items():
        check(f"审计包含 {action}", any(row["action"] == action and matches(row) for row in events))
    check("审计 JSON 不含 Webhook 明文密钥", SECRET not in json.dumps(events))
    check("验收请求 HTTP 500 为 0", http_statuses.count(500), 0)


def run(work):
    admin = Client(work, f"{TAG}/admin")
    public = Client(work)
    entrypoint(admin, public)
    member, user, locked = account_and_sessions(work, admin, public)
    webhook(admin, public)
    timeline(admin, member, user)
    audit(admin, user, locked)


def interrupt(signum, _frame):
    raise KeyboardInterrupt(f"收到信号 {signum}")


signal.signal(signal.SIGTERM, interrupt)
print(f"== PNAS M5b 验收 {BASE} ==")
failed = 0
try:
    with tempfile.TemporaryDirectory(prefix="pnas-acceptance-m5b-") as work:
        run(Path(work))
except (Exception, KeyboardInterrupt) as error:
    print(f"  ❌ {error}")
    failed = 1
finally:
    print(f"PASS={passed} FAIL={failed}")
raise SystemExit(failed)
PY
