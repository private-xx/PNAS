# M6a 目录共享、文件操作与安全回收 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让家庭成员从「共享给我」进入已有目录，完成文件整理和版本恢复；让管理员在可预览、可核查的前提下清除回收项并释放空间。

**Architecture:** 保留一棵真实节点树和现有 ACL，分开判断“入口是否可见”“整个路径是否活动”和“能否操作节点”。同一组短事务保护结构、授权和版本发布，元数据清除与物理回收分成两个独立任务。Web 消费服务端能力，不自行推断所有权。

**Tech Stack:** Java 21、Spring Boot、JPA/JDBC、PostgreSQL 16、Flyway、JUnit/Testcontainers、Vue 3、TypeScript、Element Plus、Node 22、Vite。

**Spec:** [已确认的 M6a 设计与 T1–T9 验收条件](../specs/2026-12-12-m6a-core-workflows-design.md)。T1 已完成。以下只勾选已通过任务验证和独立评审的步骤；不代表功能已上线。

## Global Constraints

- 沿用 `/api/v1`、现有错误体、Cookie 写入的 CSRF 校验。成员管理、共享设置、永久删除和管理员维护必须用交互式会话；保留 Agent 上传、清单、恢复能力。
- 参数错误 `400`、无权 `403`、不存在 `404`、冲突 `409`、ACL 或存储策略前置条件失败 `412`；媒体拒绝用 `404`。错误、审计、任务结果不得泄露私人路径、凭证或内容。
- 不重写旧 `owner_id`，不创建共享副本表，不修改 V1–V10；不做外链、配额、双向同步、历史轮换、账号物理删除或备份保留调整。
- 新增节点归目标目录所有者；`created_by` 和审计记录实际操作者。成员/组、ACL、移动复制、回滚、恢复、清除、策略及维护均审计。每项操作独立提交，媒体任务只在提交后入队；失败走重建索引，不撤销已提交操作。
- 保留期默认 30 天、范围 1–3650 天，按 UTC 整天计算；OPEN 连续空闲 30 天才可取消；GC 首次无引用至少 24 小时后另轮复检。两个实删开关独立、默认关闭，维护请求默认预览。
- 只在独立临时库、临时数据目录和专用备份目标验证删除与恢复。无可靠证据就保留；不对真实数据做清理验收。M6a 不计入 M6 连续两周试运行。

## Review Focus

1. 退组或删组撤掉 DENY，历史混合属主子树反而变得可读：整笔回滚（T2.2 `removingDenyCannotExpandLegacyTree`）。
2. 上传完成响应丢失，原文件改名后旧名又被占用：只返回原节点、原版本，不按名称重放（T3.3 `retryDoesNotFollowReusedName`）。
3. 选定永久删除后，另一端恢复又重新回收：旧时间戳不能删除新批次（T6.2 `staleTrashBatchIsRejected`）。
4. 父目录被回收，重扫并跨过 GC 保护期：恢复仍有原人工标题、简介与海报（T6.1、T7.2 `manualPosterSurvivesGcAndRestore`）。
5. 导出数据库已提交，出站备份仍在复制最后一块：GC 必须延后（T7.1 `snapshotHoldsLeaseThroughLastCopy`）。

---

## 文件与执行约定

按下表从上到下交付。每个小节有独立红绿测试和提交；后项只能使用已通过前项测试的接口。

| 阶段 | 文件职责与边界 |
|---|---|
| T2 | `iam` 处理身份和历史授权差异；`common/MutationLock` 协调短事务。 |
| T3 | `files` 负责可达路径、能力、写入与版本发布；`iam` 负责直接授权、候选和条件更新；`backup` 判断保护区。 |
| T4–T5 | `files` 实现树操作与版本读取，`media`、`stream` 负责索引可见性和播放复核。 |
| T6 | `files` 处理回收批次和策略，`stream` 保存人工资料；`job` 复用现有执行器。 |
| T7 | `blobstore` 负责物理对象、维护锁与候选；调用方负责持锁到实际使用结束。 |
| T8–T9 | `frontend/src` 只做交互与请求编排；`scripts` 启停隔离实例，`docs` 记录证据和恢复步骤。 |

从仓库根用 Bash 执行。每节 **Files** 的 `Create/Modify/Test` 是精确文件清单，花括号由 Bash 展开；`Test` 含新增或改动的测试。提交前检查这些路径无他人改动，若有则分块暂存自己的修改，不用 `save`。每次红灯必须命中指定断言或缺失接口，环境失败不算；绿灯要求所有列出的测试执行且零失败。并发用两个独立事务和屏障，不用 sleep 猜时序。

```bash
export JAVA_HOME="$PWD/.tools/jdk-21.0.12.1+1/Contents/Home"
export PATH="$JAVA_HOME/bin:$PWD/.tools/m5a-ffmpeg/bin:$PATH"
S=backend/pnas-server/src
J=$S/main/java/com/pnas/server; K=$S/test/java/com/pnas/server
D=$S/main/resources/db/migration; F=frontend/src; W=frontend/test
be() { (cd backend && mvn -B -o -s ../.tools/maven-settings.xml -pl pnas-server -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dpnas.stream.ffmpeg-bin="$(command -v ffmpeg)" -Dtest="$1" test); }
fe() { (cd frontend && node --test && npm run typecheck && npm run build); }
save() { git diff --cached --quiet && git add -- "${Create[@]}" "${Modify[@]}" "${Test[@]}" &&
  git diff --cached --check && git diff --cached --stat && git commit -m "$1"; }
```

下文 Java 简写：`me` 为 `SessionPrincipal`，`id` 类参数为 `UUID`；`NodeDto`、`VersionDto` 沿用 `FilesService` 内部记录，`EntryDto` 沿用 `AclService`。响应均保留原字段，新增字段仅作扩展。每次迁移在 `SchemaMigrationTest` 验证实际列、约束及索引，覆盖旧版本升级。以设计 §5 的请求路径和字段为准。

### T2.1 成员编辑与管理员保护

**Files:**
```bash
Create=()
Modify=($J/iam/{IamController,UserService,GroupController}.java $J/web/security/SecurityConfig.java)
Test=($K/auth/SessionAndUserAdminIntegrationTest.java $K/iam/GroupApiIntegrationTest.java)
```
**Interfaces:** 复用 `UserRepository.lockStatusUpdates()`、`UserService.updateStatus(UUID,UUID,User.Status)`；新增 `UserService.update(UUID actorId, UUID userId, String displayName, User.Role role): UserDto`，供 `PATCH /users/{id}` 调用。组仍用原 `/groups` 和 `/members` 路由。

- [x] 写 `roleChangeRevokesOnlyOnChange`：`assertThat(activeCredentials).containsExactly(0,0,0)`（会话、设备、票据）；仅改显示名、重复同值均不吊销。`concurrentDemoteAndDisable` 让两名管理员互相操作，`assertThat(activeAdmins).isEqualTo(1)`。覆盖自降级、自停用、空请求、空白显示名、普通成员和设备调用管理接口。
- [x] 跑 `be SessionAndUserAdminIntegrationTest,GroupApiIntegrationTest`，确认 PATCH 尚不可用或旧管理员仍能提交。
- [x] 在 `IamController` 仅接收 `displayName`、`role`，至少一项、登录名不可改；沿用 `ADMIN/MEMBER`。在 `UserService` 的角色和启停事务共用 `iam:user-status`，锁后重读操作者与目标，检查启用管理员下限；实际升降级同事务撤销 `http_sessions`、`devices`、删除对应 `stream_tickets` 并审计。管理路由要求启用管理员且 `me.sessionId()!=null`，不扩大 Agent 权限。
- [x] 跑 `be SessionAndUserAdminIntegrationTest,GroupApiIntegrationTest,BearerAuthIntegrationTest,AuthFlowIntegrationTest`，确认原建组、改名、加退成员、删组及个人 ACL 保留均通过。
- [x] `save 'feat(iam): 支持成员编辑并串行保护管理员身份变更'`

### T2.2 历史属主与权限差异保护

**Files:**
```bash
Create=($J/common/MutationLock.java $J/iam/{AclEvaluator,LegacyAccessGuard}.java)
Modify=($J/iam/{AclService,AclRepository,GroupService,GroupRepository}.java $J/files/NodeRepository.java)
Test=($K/iam/LegacyAccessIntegrationTest.java)
```
**Interfaces:** 将 `AclService.hasPermission(SessionPrincipal,UUID,char): boolean` 的判定提取到同签名 `AclEvaluator.hasPermission`，供服务与差异检查共用，避免相互注入。提供 `MutationLock.acquire(): void`、`LegacyAccessGuard.check(Set<UUID> nodeIds, Set<UUID> userIds, Runnable change): void`、`containsBoundary(UUID rootId): boolean`。`nodeIds` 是受影响的规则起点，不是整库节点。

- [x] 写 `removingDenyCannotExpandLegacyTree`：构造甲→乙→乙、祖先个人 r 和组拒绝；退组、删组、改 ACL 各自 `assertThat(status).isEqualTo(409)` 且成员、规则、授权不变。补加组获写、最近层改变、回收中子树、只收窄、无关组、紧急停用和普通同属主目录。
- [x] 跑 `be LegacyAccessIntegrationTest`，确认退组能意外恢复读取。
- [x] 在 `MutationLock` 取 PostgreSQL 事务级 advisory lock `pnas:tree-write`；组成员增删、删组和 ACL 替换在读旧值前取得。用带访问集合的递归查询找父子属主不同的边界及其后代（含已回收，比较恢复后的授权）。在写入前用新旧规则主体、组成员及本次增删对象确定用户并集，记录实际 `r/w/d`，执行变更、flush 并重新查询；任一新增位即抛 `409`，建议先撤正向授权。保持原 owner/ADMIN 及角色变更、停用语义。
- [x] 跑 `be LegacyAccessIntegrationTest,AclDecisionTest,GroupApiIntegrationTest,SessionAndUserAdminIntegrationTest`，确认同事务回滚且不拦截无关写入。
- [x] `save 'fix(iam): 阻止组及 ACL 变更间接扩大历史子树权限'`

### T3.1 私人根、共享入口和条件授权

**Files:**
```bash
Create=($D/V11__m6a_share_lookup.sql $J/files/NodeAccess.java $J/iam/ShareService.java)
Modify=($J/files/{NodesController,FilesService,NodeRepository}.java $J/iam/{AclController,AclService,AclRepository}.java)
Test=($K/files/SharedRootsIntegrationTest.java $K/iam/ShareAclIntegrationTest.java $K/SchemaMigrationTest.java)
```
**Interfaces:** 消费 T2.2 锁和差异检查。新增 `NodeAccess.activeChain(UUID id): List<Node>`（自身到真实根）、`ShareService.roots(SessionPrincipal me): List<NodeDto>`、`FilesService.list(SessionPrincipal me, UUID parentId, UUID shareRootId): List<NodeDto>`（保留二参重载）。`GET /nodes/home` 返回 `{id}`，`GET /nodes/shared-with-me` 返回入口数组；`NodeDto` 增加 `ownerDisplayName:String`、`capabilities:Set<String>`。`ShareService.targets(SessionPrincipal me, UUID id, String q): List<Target>`，`Target(String principalType, UUID principalId, String displayName)`；`AclService.setAcl(SessionPrincipal me, UUID id, List<EntryDto> entries, String ifMatch): List<EntryDto>` 保留旧重载。

- [x] 写 `privateAncestorsStayPrivate`：`assertThat(root.parentId()).isNull()`、`assertThat(json).doesNotContain(privateId, siblingName, hiddenChild)`。覆盖个人与组去重、嵌套直接入口、自有节点及纯管理员排除、假根、环、断链、祖先回收、非继承、全链拒绝与撤销。`staleAclDoesNotOverwrite` 断言 `412` 和首个保存结果不变；检查旧无条件 PUT、候选字段、停用账号、设备和非管理者。
- [x] 跑 `be SharedRootsIntegrationTest,ShareAclIntegrationTest`，确认缺入口和条件更新。
- [x] V11 仅加主体→节点索引。`NodeAccess` 对断链、环、任一级回收关闭访问，先查活动性再判 owner/ADMIN；私人导航逐级 r。`ShareService` 从本人/组直接含 r 的目录取候选，复核整链 ACL；有 `shareRootId` 时验证入口、包含关系和根到目标逐级 r。只返回根以下路径，根 `parentId=null`；子项先过滤再计数或分页，保留旧数组响应。
- [x] 用 `READ/CREATE/UPLOAD/RENAME/MOVE/COPY/TRASH/RESTORE/PERMANENT/HISTORY/ROLLBACK/SHARE` 表达可用动作；共享接收者不能重命名、移走、删除或转授入口。`GET /nodes/{id}/share-targets?q=…` 和目录 ACL 设置要求交互式目录管理者，按展示名匹配、稳定排序限 20，禁新增停用用户，允许移除旧项。GET/PUT 对排序后的四字段数组生成带引号的强 ETag，锁内比较 `If-Match`，失配不写。保留 `inherit=false`、非预设组合和原文件 ACL 兼容性。
- [x] 跑 `be SharedRootsIntegrationTest,ShareAclIntegrationTest,SchemaMigrationTest,NodesApiIntegrationTest,AclDecisionTest,LegacyAccessIntegrationTest`，确认未带共享参数的老客户端行为保留。
- [x] `save 'feat(sharing): 增加受限共享入口和带 ETag 的授权管理'`

### T3.2 写入归属、名称与设备保护区

**Files:**
```bash
Create=($J/backup/BackupPathPolicy.java $J/files/NodeNames.java)
Modify=($J/files/{NodeAccess,FilesService,UploadController,UploadService}.java $J/iam/AclService.java $J/backup/ManifestService.java)
Test=($K/files/SharedWriteIntegrationTest.java $K/backup/ManifestApiIntegrationTest.java $K/media/MediaTimelineServiceTest.java)
```
**Interfaces:** 基于 T3.1 `activeChain`。新增 `NodeAccess.require(SessionPrincipal me, UUID id, String action): Node` 与能力输出共用判定；`NodeNames.validate(String name): String`；`BackupPathPolicy.classify(UUID id): Zone`，`Zone=ORDINARY/BACKUP_ROOT/DEVICE_ROOT/DESCENDANT`。

- [x] 写 `sharedWritesBelongToDestination`：`assertThat(node.getOwner().getId()).isEqualTo(aliceId)`、`assertThat(version.getCreatedBy().getId()).isEqualTo(bobId)`；撤销后续块、提交、旧下载拒绝。`backupAclCannotChangeManifest` 比较操作前后 `assertThat(after.items()).isEqualTo(before.items())`，覆盖个人、组、上级继承及普通同名目录。
- [x] 跑 `be SharedWriteIntegrationTest,ManifestApiIntegrationTest`，确认新节点仍归上传者或旧授权能改清单。
- [x] 在 `NodeAccess` 及新建、重命名、上传开始/收块/提交入口按 T2.2 锁后重读（分块先查权限，接收后再在短事务内复核登记）；目录可写，覆盖还需文件 w，改名需节点与父 w。禁改私人根、接收者的共享根；名称拒绝空白、`.`、`..`、正反斜杠与控制字符。同名目录禁止覆盖；新目录和文件取父 owner，覆盖保留 owner。审计用操作者。历史 `ownershipAppliesToOwnMediaEvenUnderAnotherUsersDeniedFolder` 改用显式旧属主夹具，保留原断言。
- [x] `BackupPathPolicy` 按真实 home、直接子目录「自动备份」、属于该用户的设备 ID 和祖先链识别；根禁止改名、移走或清除。禁止向保护区新增 w/d 共享，旧授权和继承在操作时封顶只读，保留下载与复制出、本人及其 Agent 正常备份。后续 T4–T6 共用，不靠目录名全局匹配。
- [x] 跑 `be SharedWriteIntegrationTest,ManifestApiIntegrationTest,UploadApiIntegrationTest,MediaTimelineServiceTest,NodesApiIntegrationTest`，确认旧属主可读、新上传者退组不可读。
- [x] `save 'feat(files): 统一共享写入归属并保护设备备份目录'`

### T3.3 上传完成、版本追加与活动时间

**Files:**
```bash
Create=($D/V12__m6a_upload_results.sql $J/files/{VersionWriter,FileEvents}.java)
Modify=($J/files/{UploadService,UploadSessionRepository,domain/UploadSession}.java)
Test=($K/files/{UploadApiIntegrationTest,UploadServiceTest}.java $K/SchemaMigrationTest.java)
```
**Interfaces:** 保留 `UploadService.complete(UUID actorId, UUID uploadId): Completed`。新增 `VersionWriter.append(Node file, User actor, Data data): FileVersion`、`VersionWriter.from(FileVersion version): Data`，`Data(long sizeBytes, String mimeType, String manifestSha256, Instant sourceMtime, List<Part> parts)`，`Part(int seq,String blobHash,long sizeBytes)`。`FileEvents.afterCommit(Set<UUID> versionIds, Set<UUID> libraryIds): void`。

- [x] 写 `retryDoesNotFollowReusedName`：提交后追加、改名、旧名重建，重试 `assertThat(retry.nodeId()).isEqualTo(originalId)` 且 `assertThat(retry.versionNo()).isEqualTo(1)`。原结果回收、撤权或老 COMPLETE 缺标识时拒绝；两会话并发同名得到 `[1,2]`，同会话只追加一次。迁移夹具含老 OPEN 和 COMPLETE。
- [x] 跑 `be UploadApiIntegrationTest,UploadServiceTest,SchemaMigrationTest`，确认重试返回了最新或同名错误版本。
- [x] V12 新增可空 `completed_node_id/completed_version_id/completed_dedup` 和非空 `last_activity_at`，老 OPEN 从迁移时刻起算。结果标识不阻塞节点级联删除；成功收块（含去重）更新活动时间。统一先取 T2.2 锁，再按 UUID 排序锁节点、最后锁会话，锁后重查授权、冲突及状态；网络读块不占用树锁。
- [x] `VersionWriter` 从有序分块写版本、块引用和节点大小，沿用原清单算法、去重与源时间；同事务保存结果 ID 和首次去重值。重试按双 ID 校验版本所属节点与当前权限，返回原 `Completed`，缺失不猜测、不重建。`FileEvents` 提交后按版本触发 `media.scan`，按库触发 `library.scan`，入队异常只报告。
- [x] 跑 `be UploadApiIntegrationTest,UploadServiceTest,SourceMtimeUploadTest,SchemaMigrationTest,MediaJobsTest`，确认重试不新增版本和扫描任务。
- [x] `save 'fix(upload): 持久化原提交结果并统一版本追加'`

### T4 单项原子移动与复制

**Files:**
```bash
Create=($J/files/TreeTransferService.java)
Modify=($J/files/{NodesController,NodeRepository,NodeAccess,FilesService}.java $J/stream/LibraryRepository.java)
Test=($K/files/TreeTransferIntegrationTest.java $K/backup/ManifestApiIntegrationTest.java)
```
**Interfaces:** `TreeTransferService.move(SessionPrincipal me, UUID id, UUID destParentId, String name): NodeDto` 与 `copy` 同签名，供 `POST /nodes/{id}/move`、`/copy`；`name` 缺省沿用源名。复用 T2.2–T3.3 的锁、边界检测、访问策略、版本和事件服务。

- [x] 写 `moveKeepsIdentityCopyStartsAtOne`：移动保持 ID、owner、ACL 和历史；复制多层目录 `assertThat(copyVersions).containsExactly(1)`、`assertThat(blobCountAfter).isEqualTo(blobCountBefore)`，无源 ACL、旧版本、回收项、进度和票据。`crossMovesDoNotCycle` 断言互移至多一次成功。补同名、非法名、自身/后代、混合属主、跨根、不可读子项和备份区用例；失败后 `assertThat(treeAfter).isEqualTo(treeBefore)`。
- [x] 跑 `be TreeTransferIntegrationTest`，确认新路由缺失。
- [x] 每个选中项一个事务，按 T3.3 锁序重读，递归带环检测；拒绝私人根、自身或后代目标、同名（`409`，不合并）。移动限定同一私人根、源 r+d、两父 w，禁止跨历史边界；协作者还须同一有效共享根、两侧继承的主体、权限和拒绝范围相同（不能只比操作者权限）、活动后代全有 r+d 且无独立授权。改父与可选名，提交后刷新新旧库；改名也刷新。
- [x] 复制先校验全部活动源项 r 和目标 w，错误不指出不可读子项；父先子后建立新 ID 映射，按目标归属用 `append` 复用当前清单。备份区允许复制出，不接受协作者写入或移入移出。提交后对新版本、目标库发事件。
- [x] 跑 `be TreeTransferIntegrationTest,SharedWriteIntegrationTest,ManifestApiIntegrationTest,LibraryApiIntegrationTest`，确认树无环、无部分副本且清单未变。
- [x] `save 'feat(files): 原子移动和复制文件及目录'`

### T5.1 下载固定版本与条件回滚

**Files:**
```bash
Create=($J/files/VersionService.java)
Modify=($J/files/{FilesService,NodesController,RangeSpec}.java)
Test=($K/files/{VersionApiIntegrationTest,RangeSpecTest}.java $K/web/security/StreamingDownloadIntegrationTest.java)
```
**Interfaces:** `VersionService.download(SessionPrincipal me, UUID id, Integer no, String range): Download`，`Download(UUID versionId, long totalSize, RangeSpec range, InputStream stream)`，`no=null` 表示当前；`rollback(SessionPrincipal me, UUID id, int no, int expectedCurrentVersionNo): VersionDto`。对应 `GET /nodes/{id}/versions/{no}/content` 和 `POST /nodes/{id}/versions/{no}/rollback`。沿用 `RangeSpec.parse(String,long)` 和 T3.3 `VersionWriter`。

- [x] 写 `rollbackAppendsAndPinsRange`：v1→v2→回滚 v1，`assertThat(numbers).containsExactly(3,2,1)`、`assertThat(sha3).isEqualTo(sha1)`，v2 仍可取。跨 4 MiB 边界 `bytes=4194303-4194304` 返回 `206` 和正确两字节；空文件 `200` 长度 0，越界 `416`。测试并发上传改长度、双回滚、错节点版本、共享者只可下载当前。
- [x] 跑 `be VersionApiIntegrationTest,StreamingDownloadIntegrationTest`，确认历史读过宽、回滚接口缺失。
- [x] `FilesService.listVersions`、指定版本下载与回滚限活动文件 owner/ADMIN。当前与指定下载只解析一次版本 ID，按该版本计算 Range、响应头、顺序流并关闭；不再先 `sizeOf` 再查最新。锁后核对预期号，过时或选择当前版本 `409`，不存在 `404`。使用 `append` 原样复用大小、类型、源时间和有序块，写本次作者、时间、审计及提交后事件。
- [x] 跑 `be VersionApiIntegrationTest,RangeSpecTest,StreamingDownloadIntegrationTest,UploadApiIntegrationTest,SourceMtimeUploadTest`，确认并发发布无重号、陈旧请求无副作用。
- [x] `save 'feat(versions): 支持固定版本下载和条件回滚'`

### T5.2 媒体索引与实时授权一致

**Files:**
```bash
Create=()
Modify=($J/files/VersionService.java $J/media/{MediaAssetRepository,MediaTimelineService,MediaController}.java $J/stream/{StreamNodeAccess,StreamTicketService,StreamService}.java)
Test=($K/media/{MediaApiIntegrationTest,MediaTimelineServiceTest}.java $K/stream/StreamApiIntegrationTest.java)
```
**Interfaces:** 保持 `MediaTimelineService.requireReadable(SessionPrincipal me, UUID assetId): MediaAsset`；新增 `VersionService.downloadCurrent(SessionPrincipal me, UUID id, UUID expectedVersionId, String range): Download`，在 T5.1 选版时同时比较 ID。

- [x] 写 `staleAssetNeverServesNewBytes`：覆盖后暂停扫描，`assertThat(timeline).isEmpty()`，相册、月桶为零，旧详情、缩略图、正文均 `404`；重建后仅新版本出现。`revokedShareStopsPlayback` 覆盖退组、撤 ACL、祖先回收后旧票据的直放、清单、分片；另一条有效授权未撤时仍可读。
- [x] 跑 `be MediaApiIntegrationTest,StreamApiIntegrationTest`，确认旧索引仍可返回正文。
- [x] 在 `MediaAssetRepository` 的列表、游标和聚合共用可见集上限定 `file_version_id` 为节点最新版本，先过滤再分页。详情、缩略图和正文绑定同一活动版本及完整 ACL；直读、票据每次复核用户与路径，不放宽影音或备份附加限制。保留历史属主测试及文件历史下载能力。
- [x] 跑 `be MediaApiIntegrationTest,MediaTimelineServiceTest,MediaAssetRepositoryTest,StreamApiIntegrationTest,VersionApiIntegrationTest`，确认新旧版本绝不串读。
- [x] `save 'fix(media): 限定当前索引并逐次复核共享读取'`

### T6.1 回收、恢复与人工资料保留

**Files:**
```bash
Create=()
Modify=($J/files/{FilesService,NodeAccess,NodeRepository}.java $J/stream/{LibraryService,LibraryItemRepository}.java)
Test=($K/files/NodesApiIntegrationTest.java $K/stream/LibraryApiIntegrationTest.java)
```
**Interfaces:** 沿用 `FilesService.trash(SessionPrincipal me, UUID nodeId): void`、`listTrash(SessionPrincipal me): List<NodeDto>`、`restore(SessionPrincipal me, UUID nodeId): NodeDto` 与 `LibraryService.scan(UUID libraryId): Map<String,Object>`，复用 T4 的子树防护和 T3.3 的 `FileEvents`。

- [x] 写 `restoreKeepsIndependentTrash`：先删子项再删父，`assertThat(trashIds).containsExactly(parentId)`；恢复同名至 ` (restored 2)`，子项仍回收，原 ACL 重新生效。覆盖父无写、父回收、协作者越界、私人根与设备根。`manualItemSurvivesParentTrash` 断言重扫后墙、详情、计数和海报隐藏，恢复后 `assertThat(restoredItemId).isEqualTo(itemId)` 且人工内容及哈希不变。
- [x] 跑 `be NodesApiIntegrationTest,LibraryApiIntegrationTest`，确认嵌套项外露或重扫删除人工记录。
- [x] 短事务只标记选中节点，协作者仅能在共享根内按 d 和整树约束软删。只列本人最外层可恢复项，恢复限 owner/ADMIN，复核父活动可写，保留独立标记及原 ACL；记录审计并刷新库。`LibraryService` 区分移出范围与仅因回收不可见，后者保留 `manual_override OR poster_sha IS NOT NULL`，所有查询统一隐藏；自动项可重建。
- [x] 跑 `be NodesApiIntegrationTest,LibraryApiIntegrationTest,SharedRootsIntegrationTest,TreeTransferIntegrationTest,StreamApiIntegrationTest`，确认恢复后不重复建人工条目。
- [x] `save 'feat(trash): 保留独立回收标记和人工媒体资料'`

### T6.2 永久删除与可预览的过期策略

**Files:**
```bash
Create=($D/V13__m6a_trash_expiry.sql $J/common/TimeConfig.java $J/files/{TrashPurgeService,StorageAdminController,StoragePolicyService,TrashExpiryHandler,StorageScheduler}.java)
Modify=($J/files/{NodesController,NodeRepository,UploadSessionRepository}.java $J/job/JobController.java)
Test=($K/files/{TrashPurgeIntegrationTest,StoragePolicyIntegrationTest}.java $K/SchemaMigrationTest.java)
```
**Interfaces:** `TrashPurgeService.purge(UUID id, Instant trashedAt, UUID actorId): void` 供手动调用；过期任务用 `expire` 传当前任务并逐树复核执行资格。`StoragePolicyService.get(): Policy`、`snapshot(): Snapshot`、`put(SessionPrincipal me, Policy policy, String ifMatch): Snapshot`，`Policy(int retentionDays, boolean trashEnabled, boolean gcEnabled)`，对应 `GET/PUT /admin/storage/policy`。`POST /admin/storage/maintenance` 接收 `{type:'TRASH'|'GC', dryRun?:boolean, retentionDays?:number}`，仅 TRASH 预览可试算天数；返回 `{jobId:UUID}`。沿用 `JobService.enqueue(String,Map<String,Object>): UUID` 与 `JobHandler.run(Job): Map<String,Object>`。

- [x] 写 `staleTrashBatchIsRejected`：往返微秒级原值，恢复再回收后旧批次 `409`，成功 `204`。`expiryRechecksEachTree` 用注入 `Clock` 验证 `30d−1µs` 不删、`30d` 到期、策略临时延长、独立子项未到期、恢复竞争、OPEN、终态外键、混合属主、绑定媒体库根和备份保护。`assertThat(orphanRoots).isEmpty()`，实删后物理块仍在。`policyIsPreviewFirst` 断言 0/3651 拒绝、1/3650 接受、缺省预览、关闭开关阻止已入队实删。
- [x] 跑 `be TrashPurgeIntegrationTest,StoragePolicyIntegrationTest`，确认尚无清除和试算接口。
- [x] V13 增加回收时间及上传目标状态索引。`DELETE /nodes/{id}/permanent?trashedAt=…` 只接受已回收的对应批次，检查交互式 owner/ADMIN；锁内重读整树和占用，冲突时手动 `409`、后台跳过并计原因。每树独立事务，先处理指向树内目录的终态会话：已移出且原节点与原版本仍在的完成回执重绑到现父目录，其余清除。再按叶到根删除并让外键级联，保留审计；不得调用物理删除。
- [x] `TimeConfig` 提供可替换的 `Clock.systemUTC()`。`app_settings` 的 `storage.policy` 默认 `(30,false,false)`；校验 `1..3650`。管理员缩短前可预览新到期数。每天 UTC 调度 `trash.expire`，遵守 `pnas.jobs.scheduler-enabled`，去重排队；`dryRun` 缺省 true，实删必须显式启用对应开关，执行及重试每树复核当时策略和批次。仅管理员交互会话可操作维护任务，记录策略和汇总（计数字段见 T7.2）；T7.2 注册前不接受 GC 实删或投递未注册任务。
- [x] 跑 `be TrashPurgeIntegrationTest,StoragePolicyIntegrationTest,SchemaMigrationTest,NodesApiIntegrationTest,JobQueueTest`，检查升级无自动实删、预览零删除、重试不重复计数。
- [x] `save 'feat(storage): 按删除批次清除并预览回收站保留策略'`

### T7.1 保护读写、生成和出站复制的实际使用期

**Files:**
```bash
Create=($J/blobstore/MaintenanceLock.java)
Modify=($J/files/{UploadService,VersionWriter,VersionService,FilesService,TreeTransferService}.java $J/media/{MediaController,job/MediaThumbHandler}.java
  $J/stream/{LibraryService,StreamService,StreamController,TranscodeService}.java $J/backup/{scrub/ScrubService,outbound/OutboundSnapshotStore}.java)
Test=($K/blobstore/MaintenanceLockIntegrationTest.java $K/backup/outbound/OutboundBackupIntegrationTest.java $K/stream/StreamApiIntegrationTest.java)
```
**Interfaces:** `MaintenanceLock.shared(): Lease`、`sharedUntilCompletion(): void`、`tryExclusive(): Optional<Lease>`，`Lease extends AutoCloseable`。同一 PostgreSQL advisory key `pnas:source-maintenance`，跨流使用会话级锁，事务内用事务级锁；不把连接上的锁留给下一个借用者。

- [x] 写 `snapshotHoldsLeaseThroughLastCopy`：导出结束后阻塞最后一次 `syncBlob`，另一连接 `assertThat(lock.tryExclusive()).isEmpty()`；完成或异常后可取得并释放。`activeUseDefersGc` 覆盖去重写块到引用提交/回滚、巡检、异步下载中断、生成与发布 HLS、海报读取。
- [x] 跑 `be MaintenanceLockIntegrationTest,OutboundBackupIntegrationTest`，确认缺少使用期保护。
- [x] 共享锁先于树锁、行锁和转码发布锁，复制和回滚也在入口获取。写块前取得，直到 OPEN 哈希或版本引用事务结束；复用清单、读块、缩略图、海报、HLS、巡检覆盖真实 I/O，异步流关闭、异常和取消均释放。`OutboundSnapshotStore.publish` 从导出前持到最后一次源块复制完，不能在导出事务提交时释放。GC 取不到排他锁直接延后，不排队阻塞业务。
- [x] 移除 `TranscodeService.collectUnreferenced` 独立定时实删，保留发布锁供 T7.2 调用。将原立即删除测试改为断言不能绕过保护期；跨期删除在 T7.2 补齐。验证并发流不会耗尽连接池或嵌套等待同一把锁。
- [x] 跑 `be MaintenanceLockIntegrationTest,OutboundBackupIntegrationTest,ScrubIntegrationTest,StreamApiIntegrationTest,StreamingDownloadIntegrationTest,MediaJobsTest,UploadServiceTest`，检查正常、取消、异常三条路径无遗留锁。
- [x] `save 'feat(storage): 用维护锁保护源数据读写及快照复制'`

### T7.2 两轮复查的物理回收

**Files:**
```bash
Create=($D/V14__m6a_gc_candidates.sql $J/blobstore/{GcInventory,GcCandidates,StorageGcHandler}.java)
Modify=($J/job/{JobRepository,JobService}.java $J/files/{StorageAdminController,StorageScheduler,UploadService,UploadSessionRepository,VersionWriter}.java
  $J/stream/{TranscodeService,LibraryService,HlsFiles}.java $J/media/job/MediaThumbHandler.java)
Test=($K/blobstore/{StorageGcIntegrationTest,GcInventoryTest}.java $K/stream/{LibraryApiIntegrationTest,StreamApiIntegrationTest}.java $K/SchemaMigrationTest.java)
```
**Interfaces:** 消费 T6.2 `Policy` 和 T7.1 `tryExclusive`。`GcInventory.scan(): Stream<PhysicalObject>`，键 `ObjectKey(String kind,String sha,String variant)`，`PhysicalObject(ObjectKey key,Path path,String identity,long bytes)`；`GcCandidates.referenced(ObjectKey key): boolean`、`invalidate(ObjectKey key): void`。`storage.gc` 与 `trash.expire` 结果统一用 `scanned/protected/candidates/deleted/failed` 数量及 `candidateBytes/deletedBytes`，另记 `dryRun` 与跳过原因。

- [x] 写 `collectsOnlyAfterSecondUnreferencedScan`：预览和 `24h−1µs` 均 `assertThat(deleted).isZero()`，满 24h 另轮才删。覆盖历史、回收站、其他用户副本、OPEN、重新引用再释放、身份变化、中断重试、对象已消失。`interruptedMaintenanceCanResume` 断言已中断的 RUNNING 不阻断后续批次、存活任务不被重复领取。`idleUploadRechecksActivity` 断言 `30d−1µs` 仍 `OPEN`、满 30 天才可取消、锁前收到新块则不取消；`manualPosterSurvivesGcAndRestore` 用 T6.1 夹具跨期实跑后 `assertThat(restoredPosterSha).isEqualTo(originalSha)`。另测链接、错分片、未知 HLS 文件、异常挂载和查询失败。
- [x] 跑 `be StorageGcIntegrationTest,GcInventoryTest,LibraryApiIntegrationTest`，确认无候选和二次复查。
- [x] V14 持久化键、首次无引用 UTC 时间、文件身份与大小；补 OPEN 活动时间及 JSONB 引用索引，复用 V5/V8。`GcInventory` 只认源端 `FileBlobStore.blobPath`、`DerivedStore` 的 256/512 缩略图、海报、经 `HlsFiles` 验证的发布目录。逐层拒绝链接、非预期路径和未知对象，不遍历临时目录、备份目标或快照池。挂载、读取或引用查询异常立即停止实删并报告。
- [x] `StorageGcHandler` 预览可记候选但不取消上传、不删文件。实删开启后仅对空闲满 30 天的 OPEN 按锁序复核再置 `CANCELLED`；未取消全部保护。原块查所有 `version_chunks.blob_hash` 与 OPEN 哈希值，缩略图/HLS 查全部 `file_versions.manifest_sha256`，海报查全部 `library_items.poster_sha`。引用发布即撤候选；身份改变、重新引用或无法确认时不得沿用旧计时。
- [x] 每批最多 100 个，排他锁下以新快照重读开关、引用、身份和首次时间，HLS 再取发布锁；只统计实际成功删除，分批持久化进度和审计。每日去重投递；只对两类维护任务以任务级会话锁核实遗留 RUNNING，无活跃执行者才转 FAILED 重试。手动和重试同一策略；已消失的对象不重复记释放量。恢复旧库必须先禁调度、关闭两个开关、清空候选和处置遗留维护任务，重新预览。
- [x] 跑 `be StorageGcIntegrationTest,GcInventoryTest,MaintenanceLockIntegrationTest,StoragePolicyIntegrationTest,SchemaMigrationTest,LibraryApiIntegrationTest,StreamApiIntegrationTest,ScrubIntegrationTest,OutboundBackupIntegrationTest`，确认保留对象哈希不变、HLS 仅由统一策略回收。
- [x] `save 'feat(storage): 预览和分批回收经两轮确认的无引用对象'`

### T8.1 文件导航、授权与上传队列

**Files:**
```bash
Create=($F/api/sharing.ts $F/components/{ShareDialog.vue,useFileLocation.ts})
Modify=($F/views/FilesView.vue $F/api/nodes.ts $F/components/ChunkUploader.ts)
Test=($W/files-location.test.mjs $W/sharing.test.mjs)
```
**Interfaces:** 按 T3.1 对齐 `NodeDto`，`capabilities: string[]`。`getHome(): Promise<{id:string}>`、`listSharedRoots(): Promise<NodeDto[]>`、`listNodes(parentId:string|null, trash?:boolean, shareRootId?:string): Promise<NodeDto[]>`。`getAcl(id:string): Promise<{entries:AclEntry[],etag:string}>`、`putAcl(id:string,entries:AclEntry[],etag:string): Promise<void>`、`findTargets(id:string,q:string): Promise<Target[]>`（T3.1 `Target` 的 ID 用字符串）；`AclEntry` 保持四字段，`principalType:'USER'|'GROUP'`、`principalId/perms:string`、`inherit:boolean`。

- [x] 仿 `auth-session.test.mjs` 经 Vite `ssrLoadModule` 加载实际模块，写 `emptyHomeAndLateNavigation`：`assert.equal(task.parentId, home.id)`，换目录后目标不变；迟到响应不覆盖新页，失权清空，虚拟根不能写。`aclConflictNeedsReload` 断言 `If-Match` 原样发送、`412` 不自动覆盖、非预设权限原样往返。
- [x] 跑 `(cd frontend && node --test test/files-location.test.mjs test/sharing.test.mjs)`，确认新导航和条件保存缺失。
- [x] `useFileLocation.ts` 保存私人真实根、共享根和当前路径，以请求序号丢弃迟到响应。`FilesView` 提供「我的文件 / 共享给我 / 回收站」，共享根返回虚拟入口，展示来源、写入归属和服务端能力；`ChunkUploader` 保留入队时固定 `parentId` 的行为，仅在虚拟入口或真实 ID 尚未就绪时阻止入队，权限失效不悄悄改投本人空间。按用户、目标目录、文件元信息和逐块清单摘要匹配续传记录。同一上传器内，任务重叠时相同指纹只提交一次，完成后允许主动再上传。
- [x] `ShareDialog` 仅查节点的 `share-targets`，提供 `r/rw/rwd/-`、默认继承和撤销；重载冲突时保留本地修改供比对，区分授权移除与历史所有权仍在。普通成员不请求全量管理列表。
- [x] 跑 `fe`，确认 Node 测试、类型检查和构建通过。
- [x] `save 'feat(web): 支持共享导航和条件授权并固定上传目标'`

### T8.2 整理、版本与回收操作

**Files:**
```bash
Create=($F/components/{TransferDialog.vue,VersionDialog.vue,fileBatch.ts})
Modify=($F/views/FilesView.vue $F/api/nodes.ts)
Test=($W/file-actions.test.mjs)
```
**Interfaces:** `transfer(id:string,op:'move'|'copy',destParentId:string,name?:string): Promise<NodeDto>`、`rollback(id:string,no:number,expectedCurrentVersionNo:number): Promise<VersionDto>`、`purge(id:string,trashedAt:string): Promise<void>`；`versionContentUrl(id:string,no:number): string`、`runBatch(ids:string[],run:(id:string)=>Promise<void>,signal:AbortSignal): Promise<BatchResult[]>`，`BatchResult={id:string,status:'success'|'skipped'|'failed',reason?:string}`。

- [x] 写 `cancelStopsOnlyPendingRows`：`assert.deepEqual(statuses,['success','failed','skipped'])`；`keepsOriginalDeletionPrecision` 断言微秒字符串未经过 `Date` 转换，`staleRollbackReloads` 断言 `409` 后重载、不自动重放。
- [x] 跑 `(cd frontend && node --test test/file-actions.test.mjs)`，确认缺少动作编排。
- [x] 目标选择器只接受真实目录，提示共享写入归属和移动可能改变继承；冲突要求明确改名。逐项报告成功、跳过、失败，取消不打断已开始项。版本弹窗下载指定版本，回滚展示来源与已见当前号；恢复提示授权重新生效，永久删除二次确认且注明不会立即释放空间。隐藏无能力操作，`403/404` 清理失效视图。
- [x] 跑 `fe`；在 1440px 和 390px 核对路径、长文件名、触控菜单、弹窗及批量结果，不依赖悬停。
- [x] `save 'feat(web): 加入移动复制、版本恢复和按项批量反馈'`

### T8.3 成员、组和存储管理

**Files:**
```bash
Create=($F/api/storage.ts $F/components/{GroupAdminPanel,StorageAdminPanel}.vue)
Modify=($F/components/SecurityAdminPanel.vue $F/api/security.ts $F/views/JobsView.vue)
Test=($W/admin-workflows.test.mjs)
```
**Interfaces:** `updateUser(id:string,patch:Partial<Pick<UserAdminDto,'displayName'|'role'>>): Promise<UserAdminDto>`；`GroupDto={id:string,name:string,members:{id:string,username:string}[]}`，`listGroups(): Promise<GroupDto[]>`、`saveGroup(name:string,id?:string): Promise<GroupDto>`、`setMembership(id:string,userId:string,add:boolean): Promise<GroupDto>`、`deleteGroup(id:string): Promise<void>`。`getPolicy()` 和 `putPolicy(policy:Policy, etag:string)` 返回 `Promise<{policy:Policy,etag:string}>`，保存时使用强 ETag 条件写入。`maintain(type:'TRASH'|'GC',dryRun?:boolean,retentionDays?:number): Promise<{jobId:string}>`，`Policy={retentionDays:number,trashEnabled:boolean,gcEnabled:boolean}`，结果读现有 `JobDto.result`。

- [x] 写 `adminOnlyAndPreviewFirst`：普通成员 `assert.equal(adminRequests.length,0)`，仅改名不提交角色；`assert.equal(body.dryRun,true)`，缩短前先显示试算数，两个开关不互相启用。覆盖删组影响、间接扩权 `409`、异步任务失败展示。
- [x] 跑 `(cd frontend && node --test test/admin-workflows.test.mjs)`，确认缺少对应管理请求和预览流程。
- [x] 只在管理员面板加载子组件。复用组 CRUD 与成员增删，提示删组清理组 ACL、角色变更需重新登录及绑定；禁止自降级和停用自己。保留期限制 `1..3650`，试算未完成不提交缩短；实删单独确认。任务中心按 ID 展示预览、保护、实际删除、失败和字节数，区分元数据与物理回收。
- [x] 跑 `fe`，在两个宽度核对成员和管理员会话、键盘和触控确认流程。
- [x] `save 'feat(web): 补齐成员组管理和存储预览控制'`

### T9 隔离验收、回归与恢复说明

**Files:**
```bash
Create=(scripts/{acceptance-m6a.sh,m6a_acceptance.py,m6a_isolation.py} docs/m6a-delivery.md)
Modify=(scripts/restore-drill.sh README.md docs/{network-and-security,recovery-playbook,progress}.md)
Test=(scripts/test-m6a-isolation.sh)
```
**Interfaces:** `bash scripts/acceptance-m6a.sh` 自建临时环境，成功退出 `0`，用例失败 `1`，非隔离输入 `2`。不接受外部 BASE、库或数据目录。`--regression` 在脚本内部运行旧阶段及独立恢复演练；只输出脱敏计数、环境和断言结果。

- [x] 先写 `rejectExternalTargets`、`abortCleansOnlyOwnResources`：传外部地址、库配置、目录或缺失本轮标记时 `test "$rc" -eq 2`，无网络或删除动作；中断后 `test -f "$sentinel"` 且本轮临时进程已退出。跑 `bash scripts/test-m6a-isolation.sh`，确认尚无隔离入口。
- [x] 脚本参考 `restore-drill.sh`，新建 PostgreSQL 16 一次性容器、随机库、回环端口和 `mktemp` 数据/备份目录；净化继承配置，记录本轮资源 ID，清理前重验标记，禁止外部目标。仅在回环地址启动本轮构建的服务，验证实例身份后才写入。时钟边界只用测试时钟或本轮库内指定夹具，不修改系统时间、不增加生产快进接口。
- [x] 两名普通成员和一组走通授权、退出、上传、移动复制、历史下载与回滚、恢复、过期预览、显式实删、GC 复检。实际核对哈希、保留块、审计、巡检和人工海报；旧阶段 `scripts/acceptance-{m2,m3,m4,m5a}.sh` 逐个传本轮 BASE，`acceptance-m5b.sh` 用 `BASE_URL`。M4 仅使用本轮 Agent 包。恢复演练仅在同一进程内设置 `PNAS_DRILL_DB_CONTAINER` 为本轮容器 ID，拒绝外部传入；目标库启动前停破坏性调度，关闭两开关并清理旧候选、遗留维护任务，确认恢复后先预览。
- [x] 从根执行以下命令。使用 `--package` 包装两套完整 Maven 构建，限制 Testcontainers 仅创建带本轮标记、绑定回环地址的临时数据库。要求各套件零失败，ArchUnit、Agent 增量/校验/恢复、前端测试/类型/构建及隔离脚本全部成功。与基线后端 305、Agent 60、前端 1 项对照，记录真实增减和跳过原因，不把旧计数当本轮结果。

```bash
bash scripts/test-m6a-isolation.sh &&
bash scripts/test-m6a-isolation.sh --package &&
fe && bash scripts/acceptance-m6a.sh --regression
```

- [x] 在交付文档按设计 §6 逐项记录提交、环境、命令、测试数、失败原因及复验结果，补桌面/手机结果；同步 README、权限和恢复手册、进度。发布前要求数据库与源数据快照；异常先停清理、保留候选和审计，已实删只能从独立备份恢复。未通过的项目不得标为完成。
- [x] `save 'test(m6a): 交付隔离验收、全量回归与恢复操作说明'`；核对分支差异，提交审阅，不自行合并或推送。
