# M5a 影音流媒体与媒体缩略图设计

> 承接 M3 的媒体索引、时间线和浏览器直放。上游基线为 FR-STREAM-01～04、FR-MEDIA-03/06、架构 §6.5～6.7 与 ADR-08。
> [需求分析](../../requirements-analysis.md) · [架构设计](../../architecture-design.md) · [M3 设计](2026-09-28-m3-media-design.md)

## 1. 目标与出口标准

影院页可按媒体库浏览电影、剧集及照片，播放兼容视频，对其余视频按需生成 HLS，并恢复每个用户上次的播放位置。

| # | 出口标准 | 验证方式 |
|---|---|---|
| E1 | 管理员可管理电影、剧集和照片库，扫描目录并人工编辑元数据及海报。在线刮削源默认关闭（FR-STREAM-01） | 扫描样本目录，验证标题、年份、季集和人工覆盖，重扫清理移出与回收的条目 |
| E2 | 海报墙支持按标题搜索，逐条遵守节点 ACL。用户分别保存与恢复续播进度（FR-STREAM-02） | 两个账号验证可见条目、计数、海报和进度隔离 |
| E3 | 兼容视频通过 HTTP Range 直放，不兼容视频经 ffmpeg 生成按源尺寸选择的 720p/480p HLS，转码引擎可替换（FR-STREAM-03、FR-MEDIA-06、ADR-08） | 使用兼容和不兼容样本验证探测分流、码率阶梯、无放大、超时清理和原子发布 |
| E4 | HTML5 播放器支持桌面和移动端播放、跳转与续播（FR-STREAM-04） | 在桌面及移动浏览器播放直放和 HLS 样本，验证跳转、刷新恢复和结束标记 |
| E5 | 播放票据限时、绑定用户与节点，签发与消费均遵守 ACL（FR-STREAM-03/04、FR-MEDIA-06） | 验证有效、过期、跨节点和撤销授权的票据，以及所有清单和分片请求 |
| E6 | 时间线异步生成视频首秒封面和 WebP、HEIC、AVIF 缩略图（FR-MEDIA-03） | 验证受支持样本的缩略图可读，损坏或无法解码的样本以 `SKIPPED` 完成 |

## 2. 范围与阶段

- M5a 交付影音流媒体、视频封面与扩展图片缩略图。
- M5b 交付安全加固、外网访问基线、Webhook 通知通道与时间线 ACL 收敛。
- M5a-T1 交付 V9、媒体库、扫描、人工编辑、海报和续播后端。T2 接着交付转码、票据、视频封面与扩展图片缩略图。影院页和播放器随前端阶段交付。

## 3. 媒体库、刮削与海报

每个库绑定一个未回收的目录。任务 `library.scan` 复用 PostgreSQL 队列，同库已排队或执行时返回 409。扫描通过库级事务 advisory lock 串行执行，递归遍历未回收子树。电影库和剧集库索引视频，照片库索引图片和视频。以库和节点为键更新条目，清理当前扫描范围内已不可用的旧条目。

`MetadataScraper` 按文件名和库类型返回标题、年份、季号、集号。默认 `ManualScraper` 从 `片名 (2019)`、`Inception.2010.1080p`、`Show.Name.S02E10` 等文件名提取字段。未匹配时清理分隔符后作为标题。在线源默认禁用。管理员可以编辑标题、年份、季集和简介，或上传海报。设置 `manual_override` 后，后续扫描保留人工修改。

海报接收最多 5 MiB 的图片，解码后缩放至长边最多 800 px，再编码为 JPEG。按 JPEG 字节计算 SHA-256，原子写入 `derived/posters/<xx>/<sha>.jpg`，`<xx>` 为哈希前两位。读取海报先检查权限，然后使用内容哈希作为 ETag。

库列表要求对根目录有读权限。条目和海报进一步通过同一个 ACL 引擎检查各文件的读权限，计数同样逐条过滤。进度按用户和节点保存，读写要求能读该文件。审计记录建库、改库、删库、触发与完成扫描，以及人工编辑条目。

## 4. 转码与播放

`TranscodeEngine` 默认由 `FfmpegTranscodeEngine` 实现。先用 `ffprobe` 获取容器、编码、尺寸和时长，兼容组合标记为 `DIRECT` 并复用文件版本的 Range 读取。其余视频按版本入队，使用 ffmpeg 生成 H.264/AAC 的多码率 HLS。阶梯为 720p 和 480p，按源尺寸省略会放大的档位。源低于 480p 时最多保留一档源尺寸输出。

进程超时看门狗终止进程及其子进程，清理未发布目录。清单与分片先写同一文件系统内的临时目录，完整校验后原子发布至 `derived/transcode/<xx>/<versionSha>/`，随后将资产标记为 `READY`。失败记录原因供队列重试。替换或删除版本后，按版本引用回收无引用的派生目录。

`POST /api/v1/stream/ticket` 为有读权限的用户签发短时效播放票据，数据库仅存票据哈希。票据绑定用户和节点，在有效期内准许同一播放的清单、Range 和分片请求，每次读取校验票据、节点状态及其用户的当前 ACL。播放地址位于 `/api/v1/stream/{nodeId}/...`。

播放器按资源状态选择直放或 HLS。进度接口支持恢复时间点，正常播放、暂停和结束时更新当前用户的进度。

## 5. 视频与扩展图片缩略图

沿用媒体索引和异步缩略图任务。视频通过 ffmpeg 提取首秒的画面，短视频使用可用帧。扩展图片格式 WebP、HEIC、AVIF 在 ImageIO 无法解码时回退到 ffmpeg。复用现有 256/512 JPEG 缓存及尺寸上限，解码失败记录 `SKIPPED`，任务正常结束，避免进入 `DEAD`。

## 6. 数据模型（V9）

| 表 | 字段与约束 | 查询索引 |
|---|---|---|
| `libraries` | UUID 主键，唯一名称，根目录，`MOVIE/TV/PHOTO`，JSONB 选项，创建者及时间戳 | 名称唯一索引 |
| `library_items` | UUID 主键，库与文件节点唯一，标题、年份、季集、简介、海报哈希、JSONB 元数据、人工覆盖及时间戳 | `(library_id, title, id)`、`(node_id)` |
| `transcode_assets` | UUID 主键，每版本唯一，节点、版本哈希、`PENDING/RUNNING/READY/DIRECT/FAILED`、编解码信息、尺寸、时长、JSONB 档位及错误 | `(node_id)`、`(version_sha)` |
| `playback_progress` | 用户与节点组成主键，位置非负，时长可空，完成标记与更新时间 | `(user_id, updated_at desc)` |
| `stream_tickets` | UUID 主键，票据哈希唯一，用户、节点、到期和创建时间 | `(expires_at)` |

列、默认值和外键见 [V9 迁移](../../../backend/pnas-server/src/main/resources/db/migration/V9__m5a_streaming.sql)。

## 7. API 契约（`/api/v1`）

| 方法 | 路径 | 请求与响应 | 权限 |
|---|---|---|---|
| GET | `/libraries` | 可读库数组，每库含 `id, name, rootNodeId, type, options, itemCount` | 登录用户 |
| POST / PATCH / DELETE | `/libraries`、`/libraries/{id}` | 创建接收 `name, rootNodeId, type, options`，PATCH 更新提供的字段，DELETE 返回 204 | 管理员 |
| POST | `/libraries/{id}/scan` | 202 返回 `{jobId}` | 管理员 |
| GET | `/libraries/{id}/items?q=`、`/libraries/{id}/items/{itemId}` | 数组或单条。含条目元数据、当前版本的 `durationMs, hasThumb, transcodeStatus` 和本用户的 `progress`。搜索按标题子串匹配，忽略大小写 | 根目录及条目节点可读 |
| PATCH | `/libraries/{id}/items/{itemId}` | 更新 `title, releaseYear, seasonNo, episodeNo, overview`，返回更新后的条目 | 管理员 |
| PUT / GET | `/libraries/{id}/items/{itemId}/poster` | 上传原始图片字节，支持 `image/jpeg`、`image/png` 和 `application/octet-stream`。读取返回 `image/jpeg` 与 ETag，匹配 `If-None-Match` 时返回 304 | 上传需管理员，下载需根目录及条目节点可读 |
| GET / PUT | `/stream/progress/{nodeId}` | `{positionSec, durationSec, completed}`，无记录时返回 `{"positionSec":0,"durationSec":null,"completed":false}` | 文件可读 |
| POST | `/stream/ticket` | T2。接收 `{nodeId}`，返回当前播放能力与相应票据信息 | 文件可读 |
| GET | `/stream/{nodeId}/...` | T2。直放内容支持 Range，HLS 提供主清单、变体清单和分片 | 有效票据及其用户的当前读权限 |

媒体库写接口同时经过安全配置和控制器的管理员校验。会话写入沿用 `X-CSRF`。访问不存在、不可读或已回收的条目返回 404。续播位置与时长须为非负有限值。

## 8. 包边界与验收

`com.pnas.server.stream` 承载媒体库、刮削、续播、转码和票据。复用 `files`、`iam`、`job`、`media`、`audit` 和 `blobstore`。纳入 ArchUnit 的控制器包和领域包规则，禁止依赖 `com.pnas.server.web`。

T1 集成测试覆盖 V9、建库校验、并发扫描、回收清理、人工覆盖、海报校验与条件读取、条目 ACL 和续播隔离。T2 以媒体样本和超时、票据测试验证 E3、E5、E6，前端验收验证 E2 的海报墙和 E4。
