# M5b 安全加固、外网访问与通知设计

> 承接 M4b 的审计和通知通道、M5a 的流媒体入口，以及 M3 遗留的时间线 ACL 边界 R31。
> [需求分析](../../requirements-analysis.md) · [架构设计](../../architecture-design.md) · [M4b 设计](2026-12-04-m4b-outbound-backup-design.md) · [M3 交付](../../m3-delivery.md)

## 1. 目标与出口标准

服务部署到公网入口前，补齐登录防护、凭证吊销和 HTTPS 部署基线。管理员可接收 Webhook 通知，时间线列表和单条读取遵循同一套 ACL。

| # | 出口标准 | 验证方式 |
|---|---|---|
| E1 | PostgreSQL 持久化账号与 IP 失败计数，分档退避。用户可列出和吊销自己的会话。管理员可列出和启停用户，禁用立即吊销该用户的活跃会话及设备令牌 | 验证进程重启后锁定仍生效、会话归属、禁用后原 Cookie 和 PAT 返回 401、重新启用后可登录 |
| E2 | 响应包含 CSP、`X-Frame-Options: DENY`、`X-Content-Type-Options: nosniff`、`Referrer-Policy`，TLS 入口启用 HSTS。提供生产 Nginx TLS 模板、Compose TLS 覆盖和自签证书脚本 | 从 TLS 入口检查响应头、Secure Cookie 和 HTTPS 跳转，验证 SPA 与媒体播放 |
| E3 | `WebhookNotificationChannel` 实现 `NotificationChannel`，配置存入 `app_settings`。请求带 HMAC-SHA256 签名，默认阻止访问私网及环回地址，异步投递，管理员可测试发送 | 测试接收端核验正文签名，验证拒绝私网、DNS 解析结果与重定向约束，以及失败时主业务仍正常完成 |
| E4 | `MediaTimelineService` 在构造列表可见范围时折叠后代显式 `DENY` 与 `inherited=false`，收敛 R31 | 验证时间线条目、月桶计数与单条读取一致，覆盖后代拒绝、继承截断、用户和组授权 |
| E5 | 前端提供个人会话管理、管理员用户启停与 Webhook 设置页，交付 `docs/network-and-security.md` 和 `scripts/acceptance-m5b.sh` | 用管理员和普通成员验证 UI 与权限，从实际 TLS 入口运行验收脚本 |

## 2. 交付阶段

- M5b-T1 交付 V10、持久化登录保护、个人会话 API 与管理员用户管理 API。
- M5b-T2 交付安全响应头及 TLS 部署基线。
- M5b-T3 交付 Webhook 配置、签名、异步投递与测试发送。
- 后续阶段交付时间线 ACL 收敛、前端管理页面、接入指南与端到端验收。

## 3. 登录保护与凭证生命周期

| 维度 | 键 | 连续失败阈值 | 锁定阶梯 | 恢复 |
|---|---|---|---|---|
| `USER` | 首尾空白去除后转小写的用户名 | 5 | 5、15、60 分钟 | 成功登录清除该键；锁定到期后重新计数 |
| `IP` | `RequestContext.clientIp()`，缺失时跳过 | 20 | 10、30、60 分钟 | 锁定到期后重新计数；成功登录保留 IP 记录 |

到达阈值的请求仍按错误凭证返回 401，后续请求在锁定期间返回 429。已锁定的请求记录 `AUTH_LOGIN_FAILED`，账号和 IP 分别使用 `ACCOUNT_LOCKED` 和 `IP_LOCKED`。两个维度均锁定时使用账号原因。失败计数在独立事务内通过行锁串行更新，到期后首次失败从 1 开始并保留历史锁定级别。不存在的用户仍执行一次密码哈希比对，禁用用户使用正确密码登录时返回 403 并审计 `ACCOUNT_DISABLED`。

新会话记录连接 IP、清理控制字符并截断后的 User-Agent（最多 256 字符）和最后访问时间。Cookie 鉴权后按 60 秒窗口用定向更新刷新访问时间，更新条件排除已吊销会话。迁移前创建的会话允许缺少这些元数据。

管理员禁用用户时，在同一事务更新状态、吊销活跃 Cookie 会话和未吊销设备 PAT，并追加审计。凭证签发与禁用操作使用同一用户行锁。管理员不能禁用自己，也不能禁用最后一个启用的管理员。重新启用仅恢复签发新凭证的能力。

## 4. 数据模型（V10）

| 表 | 字段与约束 | 查询索引 |
|---|---|---|
| `login_attempts` | `(scope, key)` 复合主键，维度限定为 `USER/IP`，失败次数、锁定级别、锁定截止及更新时间 | `ix_login_attempts_locked`，仅含有锁定截止的记录 |
| `http_sessions` | 增加可空字段 `client_ip, user_agent, last_seen_at` | `ix_http_sessions_user_active`，按用户和创建时间索引未吊销会话 |
| `app_settings` | 字符串主键、JSONB 值，及更新时间和可空更新人 | 主键索引 |

列、默认值和外键见 [V10 迁移](../../../backend/pnas-server/src/main/resources/db/migration/V10__m5b_security_and_settings.sql)。

## 5. T1 API 契约（`/api/v1`）

| 方法 | 路径 | 请求与响应 | 权限 |
|---|---|---|---|
| GET | `/auth/sessions` | 活跃会话数组，按创建时间倒序。字段为 `id, clientIp, userAgent, createdAt, lastSeenAt, expiresAt, current` | Cookie 会话 |
| DELETE | `/auth/sessions/{id}` | 吊销自有会话，已吊销仍返回 204，非本人和不存在均返回 404 | Cookie 会话及 CSRF |
| POST | `/auth/sessions/revoke-others` | 保留当前会话，返回 `{"revoked": N}` | Cookie 会话及 CSRF |
| GET | `/users` | 用户数组，按创建时间升序。字段为 `id, username, displayName, role, status, createdAt, activeSessionCount` | 管理员 |
| PATCH | `/users/{id}/status` | 接收 `{"status":"ACTIVE"}` 或 `{"status":"DISABLED"}`，返回 204 | 管理员 |
| POST | `/users/{id}/revoke-sessions` | 吊销指定用户所有活跃会话，返回 `{"revoked": N}` | 管理员 |

Cookie 发起的写请求沿用 `X-CSRF` 校验。会话和用户列表仅返回契约字段。服务端记录 `SESSION_REVOKE`、`SESSION_REVOKE_OTHERS`、`USER_STATUS_UPDATE` 和 `ADMIN_SESSION_REVOKE`。

## 6. 外网入口、通知与时间线

生产入口由 Nginx 终止 TLS 并负责 HTTP 到 HTTPS 的跳转。后端端口仅在部署网络内可访问。TLS、代理信任边界及证书挂载写入接入指南。公网部署需要在明确信任的代理边界内识别客户端 IP，保持登录保护的 IP 维度和审计来源可信。

Webhook 复用现有通知通道和配置表，签名以投递的原始正文计算。投递端在连接前校验目标及解析地址，默认拒绝私网和环回，重定向同样受约束。异步任务处理连接、超时和失败，管理员测试发送使用同一套安全约束。

时间线在计数和分页前应用 ACL。继承截断、后代拒绝、显式授权、所有者与管理员的结果以单条读取所使用的判定语义为准。验收覆盖原 R31 中列表能看到而单条打开返回 404 的目录结构。
