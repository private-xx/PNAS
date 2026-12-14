# 云泊品牌接入 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将定稿的云舟图标、云泊名称和标语接入现有 M6b 界面和说明。

**Architecture:** 从定稿素材交付轻量同源资源，登录和侧栏共用 `BrandMark.vue`。保留现有主题、路由和会话逻辑，不加载 1024 原图。

**Tech Stack:** Vue 3、Vite、SVG、PNG、Node 测试和已有离线浏览器脚本。

**Spec:** [云泊品牌定稿](../specs/2026-12-14-yunbo-brand-design.md)

## Global Constraints

只改前端展示、测试及说明；不替换工程名、存储键、Cookie 和接口；不发布云端、不改原型。主屏幕图标为 180×180 无透明通道 PNG。

## Review Focus

- 深层路由刷新后图标仍可解码。
- 16/32 像素图标及主屏幕图标不是 SPA 回退页。
- 登录标题与角标重复时，测试按标题语义定位。
- 桌面及移动端品牌按钮名称唯一，能返回文件首页。
- 360px、短视口和双主题保留可用的登录表单。

### Task 1: 品牌接入与验证

**Files:** `docs/brand/yunbo/`、`frontend/public/brand/`、`frontend/index.html`、`frontend/src/ui/{BrandMark,AppShell}.vue`、`frontend/src/views/LoginView.vue`、`README.md`；测试 `frontend/qa/{login,shell,matrix}.mjs`。

**Interfaces:** 同源 `/brand/` 下的 `yunbo.svg`、`yunbo-16.png`、`yunbo-32.png`、`apple-touch-icon.png`。统一品牌图片使用空 alt，由相邻文字提供可访问名称。

- [x] 在登录测试中检查标题、标语、首选图标链接与各图像解码尺寸；在侧栏测试中从照片深链检查品牌按钮和回首页，再恢复原流程。矩阵改按标语确认登录页就绪。
- [x] 在 `frontend/` 用 `npm run build && node qa/login.mjs` 验证旧版因缺少云泊品牌而失败。
- [x] 接入定稿素材、标题及主屏幕元数据；保持登录图标 75px、侧栏 36px，更新 README 及素材引用。避免保留重复生产素材。
- [x] 在 `frontend/` 执行 `node --test && npm run typecheck && npm run build && node qa/matrix.mjs`；检查构建资源、登录短屏、抽屉、深浅色及 162 格矩阵。
- [x] `git diff --check`，复核无业务逻辑变更，仅提交指定文件，记录本地验收结果。

## 本地验收 · 2026-12-14

- 改动前，新增检查分别检出旧标题 `PNAS` 和缺失的「云泊」侧栏按钮。接入后，四份生产图标均与定稿逐字节一致，1024 原图仅存放在文档目录。
- 首轮回归发现灯箱翻到首张后，禁用的按钮可能使键盘焦点落到 `body`。对照旧版和本轮构建，等待两帧均能复现。`83f2369` 单独修正了焦点管理，补测两端的反向切图，未变更媒体接口。
- 修正后重新执行完整命令：108 项单测、类型检查、构建、13 个离线场景及 162 格布局全部通过。Chrome 首次初始化清理重试两次，未重试场景断言。
- 另在发布包副本中沿用既有同源首屏主题脚本，按此前保存的云端 CSP 离线复验登录、导航和灯箱，均通过。未使用真实账号，未验证实体 iPhone 添加到主屏幕。
