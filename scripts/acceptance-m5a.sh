#!/usr/bin/env bash
# 用法: bash scripts/acceptance-m5a.sh [BASE]，默认 http://127.0.0.1:8080。
# 前置: admin/admin-secret、服务端已启用调度器和 FFmpeg 缩略图、python3、
# 带 libx264/AAC/MPEG-4 编码器的 ffmpeg（可通过 PNAS_FFMPEG_BIN 覆盖）。
# 每轮创建独立成员、目录和库，断言按本轮 ID 定位。请在验收实例上运行。
set -euo pipefail

BASE="${1:-http://127.0.0.1:8080}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FFMPEG_BIN="${PNAS_FFMPEG_BIN:-$ROOT/.tools/m5a-ffmpeg/bin/ffmpeg}"
if [ -z "${PNAS_FFMPEG_BIN:-}" ] && [ ! -x "$FFMPEG_BIN" ]; then
  FFMPEG_BIN=ffmpeg
fi

echo "== PNAS M5a 验收: $BASE =="
for bin in python3 "$FFMPEG_BIN"; do
  if ! command -v "$bin" >/dev/null 2>&1; then
    echo "  ❌ 找不到可执行文件 $bin"
    echo "== 结果: PASS=0 FAIL=1 =="
    exit 1
  fi
done

python3 -u - "$BASE" "$FFMPEG_BIN" <<'PY'
import hashlib
import http.cookiejar
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError
from urllib.parse import urlencode, urljoin, urlsplit
from urllib.request import HTTPCookieProcessor, HTTPRedirectHandler, Request, build_opener
from uuid import uuid4

base, ffmpeg = sys.argv[1:]
base = base.rstrip("/")
api = "/api/v1"
passed = 0


class AcceptanceFailure(Exception):
    pass


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def ok(label):
    global passed
    print(f"  ✅ {label}")
    passed += 1


def check(label, actual, expected=True):
    if actual != expected:
        raise AcceptanceFailure(f"{label}（期望 {expected!r}，实际 {actual!r}）")
    ok(label)


class Client:
    def __init__(self, session=False):
        handlers = [NoRedirect()]
        if session:
            handlers.append(HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.opener = build_opener(*handlers)
        self.csrf = ""

    def request(self, path, label, expected=200, *, method="GET", payload=None, body=None, headers=None):
        url = urlsplit(path)
        description = label or url.path
        if url.scheme or url.netloc or not path.startswith("/"):
            raise AcceptanceFailure(f"{description}：需要同源路径")
        headers = dict(headers or {})
        if method != "GET" and self.csrf:
            headers["X-CSRF"] = self.csrf
        if payload is not None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        request = Request(base + path, data=body, headers=headers, method=method)
        try:
            response = self.opener.open(request, timeout=15)
        except HTTPError as error:
            response = error
        except OSError as error:
            raise AcceptanceFailure(f"{description}：{error}") from error
        with response:
            statuses = (expected,) if isinstance(expected, int) else expected
            status = response.getcode()
            if status not in statuses:
                raise AcceptanceFailure(f"{description}（期望 HTTP {expected}，实际 HTTP {status}）")
            content = response.read()
            if label:
                ok(f"{label} HTTP {status}")
            return response.headers, content

    def data(self, path, label, expected=200, **kwargs):
        _, body = self.request(api + path, label, expected, **kwargs)
        try:
            return json.loads(body)
        except ValueError as error:
            raise AcceptanceFailure(f"{label or path}：响应 JSON 无法解析") from error

    def login(self, username, password, label):
        headers, _ = self.request(api + "/auth/login", f"{label}登录", method="POST",
                                  payload={"username": username, "password": password})
        self.csrf = headers.get("X-CSRF-Token", "")
        check(f"{label}取得 CSRF", bool(self.csrf))


def upload(admin, directory, file):
    path = "/uploads"
    session = admin.data(path, f"创建上传 {file.name}", method="POST", payload={
        "destParentId": directory, "filename": file.name, "size": file.stat().st_size,
    })
    path += "/" + session["uploadId"]
    # 与服务端及 Web 分块协议的默认 4 MiB 保持一致。
    with file.open("rb") as source:
        for seq, block in enumerate(iter(lambda: source.read(4 * 1024 * 1024), b"")):
            admin.request(f"{api}{path}/chunks/{seq}", f"上传 {file.name} 分块 {seq}", 204,
                          method="PUT", body=block, headers={
                              "Content-Type": "application/octet-stream",
                              "X-Sha256": hashlib.sha256(block).hexdigest(),
                          })
    return admin.data(path + "/complete", f"完成上传 {file.name}", method="POST")["nodeId"]


def generate_fixtures(work, tag):
    mp4 = work / "流浪地球 (2019).mp4"
    mkv = work / "剧集样本 S01E02.mkv"
    poster = work / "poster.jpg"
    start = [ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error"]
    for size, codec, output in [("640x360", "libx264", mp4), ("1280x720", "mpeg4", mkv)]:
        subprocess.run(start + [
            "-f", "lavfi", "-i", f"testsrc2=size={size}:rate=24",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
            "-t", "2", "-c:v", codec, "-pix_fmt", "yuv420p", "-threads", "2",
            "-c:a", "aac", "-metadata", f"comment={tag}", str(output),
        ], check=True, timeout=60)
    subprocess.run(start + [
        "-i", str(mp4), "-frames:v", "1", "-c:v", "mjpeg", "-threads", "1", str(poster),
    ], check=True, timeout=30)
    check("生成两个真实视频与 JPEG 海报", all(f.stat().st_size > 0 for f in (mp4, mkv, poster)))
    return mp4, mkv, poster


def wait_for(label, seconds, poll):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = poll()
        if result is not None:
            ok(label)
            return result
        time.sleep(1)
    raise AcceptanceFailure(f"{label}：{seconds} 秒内未完成")


def scan_library(admin, library):
    job_id = admin.data(library + "/scan", "触发媒体库扫描", 202, method="POST")["jobId"]

    def poll():
        for job in admin.data("/jobs", None):
            if job["id"] != job_id:
                continue
            if job["type"] != "library.scan" or job["state"] in ("FAILED", "DEAD"):
                raise AcceptanceFailure(f"扫描任务 {job_id}：{job['type']} {job['state']} {job.get('error')}")
            if job["state"] == "SUCCESS":
                return job
        return None

    wait_for("library.scan 完成", 90, poll)


def wait_for_stream(admin, node, expected):
    def poll():
        status = admin.data(f"/stream/{node}/status", None)
        state = status["transcodeStatus"]
        if state in ("FAILED", "DIRECT", "READY") and state != expected:
            raise AcceptanceFailure(f"播放状态期望 {expected}，实际 {state}：{status.get('error')}")
        return status if state == expected else None

    return wait_for(f"播放状态为 {expected}", 180, poll)


def jpeg(response, label):
    headers, body = response
    check(f"{label}为 JPEG", headers.get_content_type() == "image/jpeg"
          and body.startswith(b"\xff\xd8") and body.endswith(b"\xff\xd9"))


def find_item(items, node):
    return next((item for item in items if item["nodeId"] == node), {})


def run(work):
    admin, member, public = Client(session=True), Client(session=True), Client()
    tag = f"m5a-{uuid4().hex[:12]}"
    password = uuid4().hex

    print("[1] 登录、生成样本与分块上传")
    public.request("/actuator/health", "服务健康")
    admin.login("admin", "admin-secret", "管理员")
    created = admin.data("/users", "创建随机普通成员", method="POST",
                         payload={"username": tag, "displayName": tag, "password": password})
    check("新用户角色为 MEMBER", created["role"], "MEMBER")
    member.login(tag, password, "普通成员")
    mp4, mkv, poster = generate_fixtures(work, tag)
    directory = admin.data("/nodes", "在管理员 home 下建目录", method="POST",
                           payload={"parentId": None, "name": tag})["id"]
    mp4_node = upload(admin, directory, mp4)
    mkv_node = upload(admin, directory, mkv)

    print("[2] E1 / E2 媒体库、人工覆盖、ACL 与续播")
    library_input = {"name": tag, "rootNodeId": directory, "type": "MOVIE"}
    member.request(api + "/libraries", "成员建库被拒绝", 403, method="POST", payload=library_input)
    library_id = admin.data("/libraries", "管理员创建 MOVIE 库", 201, method="POST",
                            payload=library_input)["id"]
    library = f"/libraries/{library_id}"
    items_path = library + "/items"
    scan_library(admin, library)
    items = admin.data(items_path, "读取扫描条目")
    check("媒体库恰有两个上传节点", sorted(item["nodeId"] for item in items), sorted([mp4_node, mkv_node]))
    movie = find_item(items, mp4_node)
    check("刮削标题", movie["title"], "流浪地球")
    check("刮削年份", movie["releaseYear"], 2019)
    found = admin.data(items_path + "?" + urlencode({"q": "流浪"}), "按标题搜索")
    check("搜索只命中电影样本", [item["id"] for item in found], [movie["id"]])

    item_path = f"{items_path}/{movie['id']}"
    poster_path = api + item_path + "/poster"
    manual = {"title": "人工标题", "overview": "人工简介"}
    admin.data(item_path, "编辑标题和简介", method="PATCH", payload=manual)
    uploaded = admin.data(item_path + "/poster", "上传 JPEG 海报", method="PUT",
                          body=poster.read_bytes(), headers={"Content-Type": "image/jpeg"})
    check("响应包含人工海报哈希", bool(uploaded["posterSha"]))
    scan_library(admin, library)
    rescanned = admin.data(item_path, "读取重扫后的电影")
    check("重扫保留人工标题和简介", {key: rescanned[key] for key in manual}, manual)
    check("重扫保留人工覆盖标记和海报", (rescanned["manualOverride"], rescanned["posterSha"]),
          (True, uploaded["posterSha"]))
    poster_response = admin.request(poster_path, "管理员读取海报")
    jpeg(poster_response, "海报")
    etag = poster_response[0].get("ETag")
    check("海报返回 ETag", bool(etag))
    admin.request(poster_path, "海报条件请求", 304, headers={"If-None-Match": etag})

    member_libraries = member.data("/libraries", "成员读取库列表")
    check("未授权成员看不到本轮库", any(row["id"] == library_id for row in member_libraries), False)
    member.request(api + items_path, "未授权成员读取条目列表", 404)
    member.request(api + item_path, "未授权成员读取单条", 404)
    member.request(poster_path, "未授权成员读取海报", 404)

    acl_path = f"/nodes/{directory}/acl"
    admin.data(acl_path, "授权成员继承目录读权限", method="PUT",
               payload=[{"principalType": "USER", "principalId": created["id"], "perms": "r", "inherit": True}])
    member_libraries = member.data("/libraries", "授权后成员读取库列表")
    check("授权后成员可见本轮库", any(row["id"] == library_id for row in member_libraries))
    member_items = member.data(items_path, "授权后成员读取条目列表")
    check("授权后成员可见两个条目", sorted(row["id"] for row in member_items),
          sorted(row["id"] for row in items))
    jpeg(member.request(poster_path, "授权后成员读取海报"), "成员读取的海报")

    progress_path = f"/stream/progress/{mp4_node}"
    for client, label, position in [(admin, "管理员", 12.5), (member, "成员", 3.0)]:
        client.data(progress_path, f"{label}保存续播进度 {position}s", method="PUT",
                    payload={"positionSec": position})
    for client, label, position in [(admin, "管理员", 12.5), (member, "成员", 3.0)]:
        progress = client.data(progress_path, f"{label}读取续播进度")
        check(f"{label}的续播进度独立", progress["positionSec"], position)
        listed = find_item(client.data(items_path, f"{label}读取带进度的条目列表"), mp4_node)
        check(f"条目列表带回{label}的进度", listed["progress"]["positionSec"], position)

    print("[3] E3 / E5 直放、多码率 HLS 与票据边界")
    direct = admin.data("/stream/ticket", "为 MP4 领票", method="POST", payload={"nodeId": mp4_node})
    wait_for_stream(admin, mp4_node, "DIRECT")
    headers, body = public.request(direct["directUrl"], "持票请求 MP4 Range", 206,
                                   headers={"Range": "bytes=0-15"})
    check("直放 Content-Range", headers.get("Content-Range"), f"bytes 0-15/{mp4.stat().st_size}")
    with mp4.open("rb") as source:
        check("直放前 16 字节与样本一致", body, source.read(16))

    admin.data("/stream/ticket", "为 MKV 领票并触发转码", method="POST", payload={"nodeId": mkv_node})
    status = wait_for_stream(admin, mkv_node, "READY")
    check("HLS 包含 720p 与 480p", {"720p", "480p"}.issubset(status["profiles"]))
    hls = admin.data("/stream/ticket", "为已转码 MKV 重领票", method="POST", payload={"nodeId": mkv_node})
    master_path = f"{api}/stream/{mkv_node}/master.m3u8"
    ticket_query = urlencode({"ticket": hls["ticket"]})
    check("返回带票的 HLS master 地址", hls["hlsUrl"] == master_path + "?" + ticket_query)
    _, master = public.request(hls["hlsUrl"], "持票读取 HLS master")
    check("主清单含码率声明和票据", b"#EXT-X-STREAM-INF:" in master and b"?ticket=" in master)
    variant_uri = "720p/index.m3u8?" + ticket_query
    check("主清单的 720p 链接携带当前票据", variant_uri in master.decode("utf-8").splitlines())
    variant_path = urljoin(master_path, variant_uri)
    _, variant = public.request(variant_path, "读取 720p 子清单")
    variant_lines = variant.decode("utf-8").splitlines()
    check("子清单含结束标记", "#EXT-X-ENDLIST" in variant_lines)
    segment = next((line for line in variant_lines if line and not line.startswith("#")), "")
    segment_uri = urlsplit(segment)
    check("首个分片链接为带当前票据的 .ts",
          bool(re.fullmatch(r"[\w.-]+\.ts", segment_uri.path)) and segment_uri.query == ticket_query)
    headers, body = public.request(urljoin(variant_path, segment), "读取首个 HLS 分片")
    check("分片为非空 video/mp2t", headers.get_content_type() == "video/mp2t" and bool(body))

    public.request(master_path, "缺票请求 HLS master", 401)
    public.request(master_path + "?ticket=invalid", "伪造票请求 HLS master", 401)
    public.request(master_path + "?" + urlencode({"ticket": direct["ticket"]}), "用 MP4 票访问 MKV", 401)
    member_ticket = member.data("/stream/ticket", "授权成员为 MKV 领票", method="POST",
                                payload={"nodeId": mkv_node})
    member_hls = member_ticket["hlsUrl"]
    public.request(member_hls, "撤权前成员票据可播放")
    admin.data(acl_path, "撤销成员目录读权限", method="PUT", payload=[])
    public.request(member_hls, "同一张成员票据立即失效", (403, 404))

    print("[4] E6 媒体任务与视频首秒封面")
    media_types = {"media.scan", "media.thumb"}
    nodes = {mp4_node, mkv_node}

    def poll_media():
        jobs = [job for job in admin.data("/jobs", None) if job["type"] in media_types]
        own = [job for job in jobs if job["payload"].get("nodeId") in nodes]
        for job in own:
            if job["state"] in ("FAILED", "DEAD") or job["attempt"] > 1:
                raise AcceptanceFailure(f"{job['type']} {job['state']}，执行 {job['attempt']} 次：{job.get('error')}")
        scanned = {job["payload"]["nodeId"] for job in own
                   if job["type"] == "media.scan" and job["state"] == "SUCCESS"}
        pending = any(job["state"] in ("QUEUED", "RUNNING") for job in jobs)
        return True if scanned == nodes and not pending else None

    wait_for("media.scan / media.thumb 排空且本轮无 FAILED / DEAD", 90, poll_media)
    asset = find_item(admin.data("/media/timeline?limit=200", "读取管理员媒体时间线"), mp4_node)
    check("时间线找到本轮 MP4 资产", bool(asset.get("assetId")) and asset["kind"] == "VIDEO")
    for size in (256, 512):
        response = admin.request(f"{api}/media/assets/{asset['assetId']}/thumb?size={size}", f"视频封面 {size}")
        jpeg(response, f"{size}px 视频封面")


failed = 1
try:
    with tempfile.TemporaryDirectory(prefix="pnas-m5a-") as work:
        run(Path(work))
except (AcceptanceFailure, OSError, KeyError, ValueError, TypeError, subprocess.SubprocessError) as error:
    print(f"  ❌ {error}")
else:
    failed = 0
finally:
    print(f"\n== 结果: PASS={passed} FAIL={failed} ==")
sys.exit(failed)
PY
