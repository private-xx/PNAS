# PNAS 网络与外网安全接入指南

面向家庭和小团队的自托管部署。[FR-NET-01 ~ FR-NET-05](requirements-analysis.md#47-网络访问与安全--fr-net) · [架构 §9 安全设计](architecture-design.md#9-安全设计要点) · [架构 §10.2 网络访问](architecture-design.md#102-网络访问fr-net)

## 安全边界

- 默认仅允许可信局域网访问，以 nginx（Compose 的 `web` 服务）作为唯一入口，并在客户端到入口的链路启用 HTTPS。nginx 在 Compose 内部网络通过 HTTP 访问 `app`，`app` 和 `db` 均不发布端口。基础 Compose 配置使用开发用 HTTP，日常使用时叠加 TLS 配置。
- Docker 发布的端口可能在宿主机的多个接口上可达。按方案限制允许访问的接口或源网段，检查宿主机防火墙、Docker 转发链和路由器规则，覆盖 IPv4 和 IPv6。
- 静态数据加密由宿主机磁盘或加密卷承担（D11）。加密范围应覆盖 `pnas-data`、`pgdata`、出站备份及数据库导出。卷挂载解锁后，仍由系统权限控制访问。
- 开放注册默认关闭（D12）。当前版本由管理员在「安全 → 用户账号管理」创建成员。禁用账号会一并吊销登录会话和设备令牌，重新启用后用户需要获取新凭证。

## M6a：谁能操作哪些数据

管理员在「安全」页管理账号、角色和组。改显示名不影响登录；实际升降级或停用会吊销会话、设备令牌和播放票据，重新启用后须重新登录、绑定设备。不能停用自己、改变自己角色或移除最后一个启用的管理员。普通成员不拥有全量账号与组列表权限。成员管理、授权、永久删除和存储维护要求交互式登录；Cookie 写请求仍须携带 CSRF，不能用 Agent 令牌代替。

| 场景 | 授权边界 |
|---|---|
| 共享目录 | 属主或管理员授权个人、组。`r` 读、`w` 写、`d` 删，`-` 拒绝。适用的继承拒绝优先，否则取最近命中层的并集。不继承只影响本条规则。保存遇 412，重新读取 ACL 和 ETag，核对后再提交。 |
| 共享给我 | 同一入口去重，不显示私人上级，入口本身不授予权限。子路径逐级校验。上传、复制新增项归目标目录属主，版本作者为实际操作者。接收者不能转授或移走共享根。撤权、退组和回收后复核所有授权来源，已发出的字节无法收回。 |
| 历史与整理 | 只有属主或管理员可读历史和回滚。移动保留直接 ACL，按新父链重算继承；协作者不能跨共享授权范围移动。复制不带源 ACL 和历史。旧混合属主不重写；删组、退组或修改 ACL 若间接扩权，返回 409，先解决冲突授权。 |
| 设备和回收站 | 「自动备份」和设备根受保护，协作者最多只读，可向普通可写目录复制，不能通过共享授权更改设备恢复清单。升级不改写旧属主；若设备目录曾存在不同属主的节点，要另行核对其所有权，不能仅凭移除 ACL 认定对方已失去全部权限。`d` 只允许按范围软删；恢复和永久删除限属主或管理员。永久删除须确认原始 `trashedAt`，409 时重查，不能盲重试。 |

### 存储维护与部署约束

- 管理员先在「存储策略」试算到期数量、预览物理回收，按任务 ID 查看结果和审计。保留期 1–3650 天，默认 30 天，按 UTC 的完整天数计算。每日 03:00 UTC 分别提交 `trash.expire`、`storage.gc`，各开关关闭时仅预览。手动维护省略 `dryRun` 也只预览。缩短天数先试算；两个开关分别确认，保存会同时影响每日与手动维护。个人手动永久删除是独立的批次确认，不受自动过期开关保护。
- 交互管理员调用 `GET /api/v1/admin/storage/policy`，保存响应的强 `ETag`（含双引号）和同一响应中的 `retentionDays`、`trashEnabled`、`gcEnabled`。`PUT` 同一路径发送这三个字段、`X-CSRF` 和原样的 `If-Match`；成功返回新策略与新 `ETag`。缺少条件、过期、弱标签或 `*` 均返回 `412`。必须重载、复核两个开关和保留期，重新试算或预览；不得自动换新标签重发旧表单。
- 过期按树锁后重读策略、批次、子项和上传占用；嵌套未到期、混合归属、活动上传、受保护路径及媒体库根会阻止清除。清除元数据不代表释放磁盘。GC 仅在实删时复核并取消连续空闲满 30 天的 OPEN；此前已收块受保护。历史版本、回收项、副本、其他用户、人工海报和在用派生文件都须保护。首次确认无引用满 24 小时后，另轮排他复查才可能删除；重新引用、身份或证据代次改变需重新计时。旧 HLS 小时实删已移除。备份目标、快照池和临时目录不在 GC 范围内。
- 源卷独占写入，所有实例遵守同一发布锁和维护锁。PostgreSQL 须直连或保有真实会话语义，不支持事务级复用代理；为长流、备份和维护预留额外连接。断连后本机拒绝复用失锁会话并阻止本机 GC；其他实例无法通过已释放的锁判断旧读者是否仍在使用文件。立即停清理、保留证据，按[恢复手册](recovery-playbook.md)核验后重新预览。禁止在未核验的卷上启动清理。

## 方案一（默认）· 局域网 HTTPS

1. 在 NAS 的局域网接口上开放 PNAS 入口。保留路由器 WAN 入站拦截，关闭指向该入口的端口转发、UPnP 映射和 DMZ。
2. 从仓库根目录运行以下命令。首次部署才复制 `.env.example`，把 `deploy/.env` 的 `POSTGRES_PASSWORD` 改成随机长密码。将示例域名和 IP 换成客户端实际使用的地址，写入证书的 SAN。

   ```bash
   cp -n deploy/.env.example deploy/.env
   chmod 600 deploy/.env
   scripts/gen-self-signed-cert.sh deploy/certs pnas.home.arpa 192.168.1.10
   docker compose --env-file deploy/.env -f deploy/docker-compose.yml -f deploy/docker-compose.tls.yml up -d
   ```

   全新实例在启动时可用临时 Compose 覆盖文件引导管理员。把以下内容保存为 `deploy/bootstrap.local`，在 `deploy/.env` 设置 `PNAS_BOOTSTRAP_ADMIN_PASSWORD`，再在启动命令的 `up` 前追加 `-f deploy/bootstrap.local`。默认用户名为 `admin`。确认管理员能登录后，从 `deploy/.env` 移除初始密码，用上面的两份配置重新运行 `up -d`，使容器移除引导环境变量。

   ```yaml
   services:
     app:
       environment:
         PNAS_BOOTSTRAP_ADMIN_PASSWORD: ${PNAS_BOOTSTRAP_ADMIN_PASSWORD:?set an initial admin password}
   ```

3. 通过可信渠道把 `server.crt` 导入客户端的证书信任存储，或使用客户端提供的自定义 CA 配置。私钥 `server.key` 留在服务端。用 `https://pnas.home.arpa:8443` 或证书 SAN 中的 IP 访问。
4. 检查 HTTP 跳转和证书校验。TLS 覆盖配置启用 TLS 1.2/1.3，并将 `PNAS_REQUIRE_TLS=true` 注入 `app`，为会话与 CSRF Cookie 设置 `Secure` 属性。nginx 的默认宿主机端口为 HTTP `8080`、HTTPS `8443`。

   ```bash
   curl -I http://pnas.home.arpa:8080/
   curl -I --cacert deploy/certs/server.crt https://pnas.home.arpa:8443/
   ```

   第一条应返回指向同一主机 HTTPS 端口的 `301`，第二条应通过证书和主机名校验。可仅开放 HTTPS 端口，省去 HTTP 跳转入口。自签名证书轮换时，在新目录生成证书，更新 `PNAS_TLS_CERT_DIR`，重建 `web` 并分发新的 `server.crt`。

## 方案二（推荐外网）· Tailscale / WireGuard 叠加网

PNAS 主机继续使用方案一的 HTTPS，只把访问范围从局域网扩到获准的 VPN 节点。客户端在外网通过叠加网地址访问，PNAS 主机和家庭路由器无需发布公网服务端口。

1. **Tailscale**：在 NAS 和授权客户端安装 Tailscale 并加入同一 tailnet。审批设备，通过 ACL 或 grants 只允许指定用户或设备访问 NAS 的 HTTPS 端口（默认 TCP `8443`）。用 NAS 的 MagicDNS 全名或叠加网 IP 作为访问地址，并将该地址写入证书 SAN。保持 Tailscale Funnel 关闭。
2. **WireGuard**：NAS 和外部客户端可主动连接已有的 WireGuard 网关或公网中转节点，公网 UDP 监听只设在网关或中转节点。为每个对端单独分配密钥和隧道地址，在 `AllowedIPs` 中只下发接入所需路由，通常是 NAS 隧道地址的 `/32` 或 `/128`。在网关上允许授权节点访问 NAS 的 HTTPS 端口。NAS 在 NAT 后且需维持入站路径时，可按需配置 `PersistentKeepalive = 25`。
3. 在 NAS 防火墙只允许可信局域网和叠加网接口访问 `web` 的发布端口。校验 Docker 发布端口的转发链。使用 iptables 后端时可在 `DOCKER-USER` 管理转发权限，使用 nftables 后端时在相应的转发链配置等效规则。继续拦截来自物理 WAN 接口的访问。
4. 用手机蜂窝网络验证。连上 VPN 后，可以通过带有效证书的域名或叠加网 IP 登录并访问文件。断开 VPN 后，从同一网络访问该入口应失败。

## 方案三（进阶）· 公网域名 + 反向代理

### 正式证书与入口

1. 为 `pnas.example.com` 配置指向公网入口的 DNS `A` 或 `AAAA` 记录。通过可信 CA 或 ACME 签发包含该域名的证书，例如使用 ACME DNS-01 验证。只发布已配置防火墙和 TLS 的地址。
2. 若由仓库自带 nginx 直接终止 TLS，将证书完整链放到 `PNAS_TLS_CERT_DIR/server.crt`，将对应私钥放到 `PNAS_TLS_CERT_DIR/server.key`。限制私钥权限（通常为 `0600`），在 `deploy/.env` 设置 `PNAS_HTTP_PORT=80`、`PNAS_HTTPS_PORT=443`，再运行方案一的 TLS 启动命令。路由器和防火墙只放行到 `web` 的 TCP `80` 和 `443`。端口 `80` 负责跳转到 `443`。
3. 若已有统一入口，可由外层反代持有正式证书、在 `80` 跳转并在 `443` 接收流量。保留 PNAS 的 TLS 覆盖配置，用受信的内部 HTTPS 将请求转至 `web`，校验上游证书及其主机名，仅允许外层反代访问上游端口。保持前端、`/api/` 和 `/events` 同源，禁用 SSE 缓冲并放宽读取超时。外层代理应允许至少 8 MiB 请求体，以兼容 4 MiB 分块上传。
4. 为证书配置自动续期。直接使用仓库 nginx 时，续期钩子需更新挂载目录内的完整链和私钥，进入 `web` 容器先执行 `nginx -t` 再执行 `nginx -s reload`。从外网分别用 `curl -I http://pnas.example.com/` 和 `curl -I https://pnas.example.com/` 验证跳转、可信证书链和安全响应头。

### 代理信任与登录 IP

代理只信任来自已知上游的转发信息。公网第一跳应去除请求携带的 `Forwarded` 和 `X-Forwarded-*` 值，按实际连接重建 `X-Forwarded-For`、`X-Forwarded-Proto` 等所需头部，并限制允许的 `Host`。若入口前还有 CDN 或负载均衡器，仅在入口拒绝其他来源直连且上游地址受控时，才采信其设置的客户端 IP 元数据。仓库的 TLS nginx 配置会重建发给 `app` 的转发头。

PNAS 的登录失败计数、审计和新会话「来源 IP」使用后端收到的原始连接地址。通过 nginx 接入时，记录通常是内层代理的地址。多个客户端经同一代理时会共享后端的 IP 锁定额度。把按客户端 IP 的限速配置在可信入口的 `POST /api/v1/auth/login` 上。后端仍按账号和连接 IP 持久化累计失败次数。账号连续失败达到 5 次、连接 IP 达到 20 次会触发对应的分档锁定，锁定期间返回 `429`。

### 公网开放前检查

- [ ] 公网可达的 PNAS 端口只有 `80/443`。从外网确认 `app`、`db`、内部反代端口和旧的 HTTP 调试入口均不可达。
- [ ] `80` 跳转到 `443`，证书链、域名与续期配置正确。浏览器登录后可见 `PNAS_SESSION` 的 `HttpOnly`、`Secure`、`SameSite=Lax` 属性，以及 CSRF Cookie 的 `Secure` 属性。
- [ ] HTTPS 响应带有 HSTS、CSP、`X-Content-Type-Options`、`X-Frame-Options`、`Referrer-Policy` 和 `Permissions-Policy`，代理错误响应也带安全头。
- [ ] 在可信入口配置并验证按客户端 IP 的登录限速。在测试环境验证后端锁定、`429` 及审计记录，以免测试触发生产环境共享代理的 IP 锁定。
- [ ] 保持开放注册关闭，管理员使用强密码，给每位成员单独开账号。检查「我的登录会话」并吊销不再使用的会话和设备令牌。
- [ ] 数据库密码、TLS 私钥、Webhook 密钥和备份都限制访问。定期更新镜像和宿主机补丁，并验证加密备份可恢复。

## Webhook 签名验签

在「安全 → 外部通知 Webhook」填写 HTTPS 接收地址、通知级别和双方共享的签名密钥。保存配置后点击「发送测试通知」。发送端默认拒绝目标解析到私网、环回等受限地址，也不跟随重定向。

| 请求头 | 值 |
| --- | --- |
| `X-PNAS-Event` | 事件类型，`notification` 或 `test` |
| `X-PNAS-Timestamp` | 发出请求时的 Unix 时间戳，单位为秒 |
| `X-PNAS-Signature` | 配有密钥时发送，格式为 `sha256=<小写十六进制摘要>` |

签名算法为 `HMAC-SHA256(secret, timestamp + "." + rawBody)`。密钥用 UTF-8 编码，消息由时间戳原文、一个 ASCII 句点和 HTTP 请求体原始字节拼接。接收端先验签，再解析 JSON。校验时间戳窗口，并在处理通知时按已签名正文中的 `id` 去重，避免窗口内重放或重试造成重复处理。需要按事件类型分发时，使用已验签正文中的 `event`，或检查它与请求头一致。

以下 Python 可保存为 `verify_webhook.py`。在接收端，把框架读取的原始请求体和两个签名头的值传给 `verify_webhook`，缺少请求头时传空字符串。只在函数返回 `True` 后解析和处理事件。

```python
import hashlib
import hmac
import os
import re
import sys
import time


def verify_webhook(raw_body: bytes, timestamp: str, signature: str, secret: str) -> bool:
    if not secret or not re.fullmatch(r"[0-9]{1,12}", timestamp):
        return False
    if not re.fullmatch(r"sha256=[0-9a-f]{64}", signature):
        return False
    if abs(int(time.time()) - int(timestamp)) > 300:
        return False
    signed_data = timestamp.encode("ascii") + b"." + raw_body
    digest = hmac.new(secret.encode("utf-8"), signed_data, hashlib.sha256).hexdigest()
    return hmac.compare_digest(f"sha256={digest}", signature)


if __name__ == "__main__":
    timestamp, signature = sys.argv[1:]
    secret = os.environ["PNAS_WEBHOOK_SECRET"]
    if not verify_webhook(sys.stdin.buffer.read(), timestamp, signature, secret):
        sys.exit("验签失败")
    print("验签通过")
```

也可以在 Bash 中核对刚采集的投递。将共享密钥通过环境变量 `PNAS_WEBHOOK_SECRET` 注入，将接收的时间戳和签名头值分别放入 `timestamp` 和 `signature`，原始请求体保存到 `raw-body.json`。

```bash
python3 verify_webhook.py "$timestamp" "$signature" < raw-body.json
```
