# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

**AIWatch** — an AI-usage observability platform for engineering teams. A Go client (`aiwatchd`) on each
developer machine reads local AI-tool session stores (Cursor, Claude Code, Codex, Hermes, OpenClaw,
OpenHarness) and reports usage; a Spring Boot monolith ingests, aggregates, scores, and serves a React
console. (Repo was renamed from *ai-work-platform*; the `am`/`com.am` prefix = "AI Monitoring".)

This file is the orientation layer. Deeper, authoritative docs already exist — read them rather than
re-deriving: **`AGENTS.md`** (navigation + machine-readable constraints), **`ARCHITECTURE.md`** (component
map), **`docs/architecture/LAYERS.md`** (layering rules + how to fix violations), `docs/design/` (product
specs; `legacy/` is v1.x), `docs/golden-principles/`, and per-module `CLAUDE.md` files (below).

## Per-module CLAUDE.md map

| Working in… | Read |
| --- | --- |
| Go client overall (build, CLI, reporting, lifecycle) | [`agent/CLAUDE.md`](agent/CLAUDE.md) |
| Adding/parsing an AI-tool collector | [`agent/internal/monitors/CLAUDE.md`](agent/internal/monitors/CLAUDE.md) |
| Spring backend (ingest, layering, schema, auth) | [`server/CLAUDE.md`](server/CLAUDE.md) |
| The LLM analysis/report engine | [`server/src/main/java/com/am/server/insight/CLAUDE.md`](server/src/main/java/com/am/server/insight/CLAUDE.md) |
| The admin console SPA | [`server/src/main/frontend/CLAUDE.md`](server/src/main/frontend/CLAUDE.md) |

## Commands

```bash
# Agent (Go 1.25)
cd agent && go test ./...
cd agent && bash build-dist.sh                  # cross-compile 4 platforms into dist/install/

# Backend (Spring Boot 3.2 / JDK 17). Use the wrapper ./gradlew (pinned Gradle 8.7).
# The machine's global `gradle` is 9.2.x, which BREAKS the build: io.spring.dependency-management mutates
# `runtimeOnly` after testRuntimeClasspath resolves -> `:test` / `bootJar` hard-fail. Always ./gradlew.
cd server && ./gradlew bootRun                    # dev profile, :8081, auto-imports sql/schema.sql
cd server && ./gradlew test                       # includes the ArchUnit boundary check
cd server && ./gradlew bootJar                    # build/libs/aiwatch-server-*.jar (SPA bundled in)

# Frontend (React 18 / Vite 5 / pnpm) — usually built by Gradle; only for live HMR:
cd server/src/main/frontend && pnpm install && pnpm dev   # :5173, proxies /api -> backend

./scripts/check-consistency.sh                   # docs/harness consistency gate
```

## End-to-end data flow

```
local AI tools ──read──> aiwatchd monitors ──HMAC report──> /api/v1/agent/report
                                                              │
                                                   agent/ingest upsert
                                                              ▼
        ai_session / ai_session_event / ai_session_message (MySQL `am`)
                                                              │
                                ┌─────────────────────────────┴───────────────┐
                       DailySummaryAggregator                          insight (dual-LLM judge)
                                │                                              │
                          daily_summary  ───────hours input───────►  analysis_report (+ _user)
                                │                                              │
                                └────────────► REST + SSE ◄────────────────────┘
                                                    │
                                            React console (/people, /dashboard, /analysis, …)
```

## Cross-cutting things to get right

- **`./gradlew` (wrapper, Gradle 8.7), not the machine's `gradle`** — global gradle is 9.2.x and breaks
  `:test`/`bootJar` (dependency-management plugin mutates `runtimeOnly` post-resolution). AGENTS.md updated.
- **Schema is one idempotent file**: `server/src/main/resources/sql/schema.sql` (`hibernate.ddl-auto=none`,
  no Flyway). Additive columns also go through boot-time `*SchemaPatches` classes — never rely on auto-DDL.
- **Layering is test-enforced**: persistence-model packages must not import HTTP-adapter packages
  (`com.am.server.architecture.BoundaryTest` fails the build otherwise — see `docs/architecture/LAYERS.md`).
- **`daily_summary` (live) ≠ `usage_report` (legacy, no writer)**: the current report engine is insight's
  `analysis_report` via `POST /api/v1/admin/analysis/generate`. The README's "报告中心 / `UsageReportGenerator`
  / `reports/generate-*`" section is stale v1.x — don't chase it.
- **v2.12 派生预聚合表**：`capability_daily`（能力使用日聚合，喂 `/capability`）与 `git_commit_attribution`
  （commit→AI 归因，喂 `/attribution` 与北极星渗透率）都是**纯派生物**——口径变更可整表重算（启动期
  backfill 走 sys_config marker），页面查询只打这两张表、不实时扫 `slash_hits_json`/`tool_name`/JOIN。
  规格：`docs/design/管理后台-产出归因与能力使用分析-v1.0.md`。
- **写入这三张表前先想清楚它会不会无限涨**。2026-07 生产根分区被打满一次，三个源头都是"只增不减"：
  binlog（无保留期，41G）、`agent_nonce`（有清理方法但零调用方，103 万行）、`git_commit_file.patch_gzip`
  （3.5G，占 am 库一半）。现在分别由 MySQL `binlog_expire_logs_seconds=3d`、`AgentNonceCleaner`、
  `GitCommitPatchRetentionCleaner` 兜住。**`patch_gzip` 默认只留 60 天**（`sys_config
  git.patch_retention_days`），超期只清 blob、保留文件行——所以别在 patch 内容上建新功能，
  它只服务 `GET /api/v1/git-commits/patch` 那一个抽屉。
- **`@Modifying(clearAutomatically = true)` 必须同时开 `flushAutomatically`**。1.3.2 之前
  `GitCommitFileRepository#deleteByCommitId` 只开了前者：`ingestOne` 里 `save(commit)` 刚 persist、
  INSERT 还挂在持久化上下文，紧接着这条 bulk DELETE 的 `em.clear()` 就把它丢了——无异常、无回滚、
  日志照报 `inserted=N`，`git_commit` 从 2026-07-01 起再没进过一行（id 序列却跑到 44 万），
  子行照落，攒出 200 万孤儿 `git_commit_file` / 8.8G，归因与渗透率全线空转。孤儿由
  `GitCommitPatchRetentionCleaner#sweepOrphans` 兜底（保留期那条 SQL 要 `JOIN git_commit`，选不中孤儿）。
- **commit 是不可变的**：同一个 `(repo_url, commit_hash)` 重报不得整表重写 `git_commit_file`——
  ROW binlog 会把 MEDIUMBLOB 的前后镜像各记一遍，零变更的重报也要写 2 倍 blob 字节。守卫见
  `GitCommitIngestService#isRicherThanStored`（只有带来更多 patch / 更多文件行才重写）。
- **HMAC 决定了请求体必须全量进内存**（`CachedBodyHttpServletRequest`，gzip 请求还要再持一份解压副本），
  所以"并发数 × 单请求体积"直接吃堆。容器 `-Xmx2g`，Tomcat 因此限到 50 线程、Hikari 池 40——
  调大任一项前先算这道乘法。
- **MySQL 容器的缓冲池必须显式给**。compose 不写 `--innodb-buffer-pool-size` 就是 MySQL 自带的 128M，
  而 am 库 12.8G——池子占 1%，`git_commit_file`（9.1G）ingest 写 patch 时反复把
  `ai_session_message` / `ai_session_event` 的页挤出去（2026-08 实测 43% 的预读页没被用就被驱逐、
  累计 7.15 亿次物理读），员工数据近 30 天稳定打穿 15s 超时，SQL 侧削完重复扫描也没用。现走 `.env`
  的 `MYSQL_BUFFER_POOL_SIZE` / `MYSQL_MEM_LIMIT`（现网 3G/4g）。它是**动态参数**，排查时
  `SET GLOBAL innodb_buffer_pool_size=…` 可在线增减验证，确认后再落 compose；只填 1G 的整数倍，
  否则被静默向上取整。和上一条合起来算：单机内存 = server 堆 + 缓冲池 + 系统，别只盯一头。
- **Admin console lives at `/console`, not `/`** (Vite `base:/console/` + Router `basename`). Root `/`
  serves a standalone public install landing (`resources/landing/install.html` via `LandingController`) that
  exposes no admin SPA/routes — so employees fetching the installer can't browse the backend. `WebConfig`
  serves the SPA under `/console/**`; `ConsoleAccessFilter` optionally IP-gates `/console`, `/api/v1/admin/**`,
  `/api/v1/dashboard/**` via `console.ip_allowlist` (empty = open). `/install/**` is token-gateable via
  `install.token` (`InstallTokenInterceptor`); installer scripts verify binary sha256 against `manifest.json`.
- **Agent ↔ server auth is HMAC** (`X-Agent-*`, ±300 s window, nonce replay guard); **admin auth** is a
  7-day session **or** `X-Admin-Token`. Spring Security now requires `authenticated()` on `/api/v1/admin/**`
  (X-Admin-Token bridged by `AdminTokenAuthenticationFilter`); the empty-token bypass is gone and
  `AuthConfigStartupGuard` refuses prod boot on empty/default credentials. Employees never log into the backend.
- **Agent env vars use the `AM_*` prefix**; server admin/db config uses `AIWATCH_*` / `DB_*`.
- **Verify before claiming done**: `cd server && ./gradlew test`, `cd agent && go test ./...`,
  `./scripts/check-consistency.sh`.
