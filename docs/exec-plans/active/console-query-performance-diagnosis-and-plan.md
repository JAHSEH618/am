# 控制台查询超时诊断与提速计划

> 日期：2026-12-15  
> 范围：`server/` 控制台读路径、相关聚合/报告任务、前端请求行为  
> 性质：**静态代码审查 + 整改计划**；未执行生产 EXPLAIN / 慢日志分析，未修改业务代码  
> 目标：不是只把超时错误包装得更好，而是**消除慢查询本身**

> 当前进度（2026-12-16）：本轮收尾已统一查询预算入口与异步传播、single-flight 等待/stale 降级、后台任务拒绝映射与逐日预算/区间限制/失败状态、连接预算复核、MySQL 集成测试入口。验证：`go test ./...`、`./gradlew test`、`mysqlTimeoutIntegrationTest`、前端构建、`check-consistency.sh` 均通过。Phase 0 的 Top10 证据与 Phase 2 结构优化仍未开始。

## 0. 文档使用方式

本计划分三层：

- **Phase 0：测量先行**——先在安全环境收集证据，再决定改什么。
- **Phase 1：快速止血**——限制爆炸半径、隔离重任务、防止慢查询拖垮全站。
- **Phase 2：结构性提速**——只对已被数据证明值得做的页面做预聚合、查询重写、分页和索引改造。

任何结构性优化都必须满足：**指标口径不悄悄改变、上线可回滚、验收可复现**。

---

## 1. 静态审查结论

现有多层防护：

- 前端 axios 默认 15s 超时，切窗会取消旧请求（`server/src/main/frontend/src/api/client.ts`）。
- 控制台 GET 的 SELECT 通过 `ConsoleQueryBudgetFilter` 注入 20s `MAX_EXECUTION_TIME`。
- Hikari 取连接 5s 超时、池 40。
- 多个页面已有 TTL / single-flight 缓存、覆盖索引、异步 freshness、预聚合表。

主要风险假设（需用 Phase 0 数据证实）：

| 风险 | 关联代码 | 需要验证 |
|---|---|---|
| 整窗事件/消息扫描 | `DashboardController`、`PeopleController`、`ProjectsWindowSnapshotCache`、`ModelsController`、`ToolStatController` | 扫描行数、DB 时间、窗口长度与耗时关系 |
| 回退路径成本 | `AiPenetrationService`、`GitCommitRepository`、`AiSessionMessageRepository` | 回退触发频率、回退单次成本、可否下线 |
| 审计进度计数 | `AiSessionRepository` pending/stable 计数 | 是否走索引、轮询频率、缓存效果 |
| 大结果集和大字段 | `AiSessionController` 列表/详情、报告详情、Slash JSON 合并 | 网络/解压/序列化耗时占比 |
| N+1 / 重复扫描 | `ReportAggregator`、`ProjectsController`、`DashboardController` | 同请求 SQL 次数和重复扫描 |
| 缓存等待 | `TtlSingleFlightCache` | miss 时等待分布、loader 取消语义 |
| 后台资源争用 | `AnalysisJobRunner`、`ReportAggregator`、聚合/回填 executor | 连接池占用、锁、CPU/IO 竞争 |
| POST/审计/SSE 未覆盖 20s SELECT 预算 | `ConsoleQueryBudgetFilter` | 哪些端点需要独立预算 |

> 上述是**排查清单，不是既定根因**。不得在未测量前把所有页面都改成预聚合。

---

## 2. Phase 0：测量先行（0.5–1 天）

### 2.1 安全约束

- **不在生产主库直接跑 `EXPLAIN ANALYZE`**。它会真实执行 SQL；只允许在副本/脱敏生产快照/Lab 环境执行，且必须限制时间窗、加 `MAX_EXECUTION_TIME`、避开高峰。
- 生产库只使用轻量观测：`EXPLAIN FORMAT=JSON`、慢查询日志、performance_schema 摘要；采样开启，结束后关闭。
- 测试数据需覆盖：30 天窗口、大结果集、长会话、缓存 miss、报告生成并发、回填并发。

### 2.2 必采数据

每个候选慢请求记录：

- endpoint、参数（窗口/分页/过滤）、响应码、总耗时；
- DB 耗时分解：连接池等待、每条 SQL 耗时、扫描行数、返回行数；
- cache hit/miss、single-flight 等待、loader 耗时；
- 后台任务并发数、连接池占用、慢 SQL digest；
- 超时/取消是否真正停止 DB 工作。

现有 `/api/v1/admin/perf/slow-requests` 只保留最近 200 条 HTTP 入口耗时，不含 SQL 与池中等待。Phase 0 需要补：

1. 统一 SQL timing 采集（datasource proxy / Hibernate inspector），按 request id 关联；
2. Hikari 指标、DB 慢日志、performance_schema digest；
3. 缓存命中/等待指标、后台任务指标；
4. 测试前清空 slow-requests，测试后导出快照，避免环形缓冲覆盖。

### 2.3 输出

一张按 DB 总耗时排序的 Top 10 慢接口表：

| 排名 | API | 窗口 | P50/P95/max | 主要 SQL | 扫描行数 | 缓存命中 | 背景负载 | 改进假设 |
|---|---|---|---|---|---|---|---|---|
| 1 |  |  |  |  |  |  |  |  |

每条记录进入 Phase 1 或 Phase 2，不得跳过证据直接做全量预聚合。

---

## 3. 优先级与并行拆分

### 3.1 排序原则

- **P0**：降低爆炸半径、补齐证据、控制高风险回退；先做小、可回滚、收益独立于根因的事项。
- **P1**：由 Phase 0 证据确认的高频或高 DB 耗时页面；优先 Dashboard / Sessions / People，其次 Projects / ModelsTools。
- **P2**：大型结构改造；仅在测量证据表明值得做，或 P1 措施无法满足目标时启动。
- 测量和止血可并行，结构性方案需在证据后开工；同一 endpoint 的查询重写与预聚合不可同时盲改，先确定路径再实现。

### 3.2 工作包优先级与依赖

| ID | 工作包 | 优先级 | 前置依赖 | 可并行性 |
|---|---|---|---|---|
| M0 | SQL timing / Hikari / cache / background 指标 + 固定 perf 夹具 | P0 | 无 | 与 P0 止血并行 |
| B1 | 请求级 deadline、statement cancel、共享 loader 等待策略 | P0 | M0环境、TDD取消测试 | 可独立开发，合入需控制共享文件 |
| B2 | single-flight/stale 缓存策略与等待上限 | P0 | B1语义约定 | 可与B1并行，合入需控制共享文件 |
| B3 | 管理端重任务异步化/排队/区间批次限制 | P0 | 不依赖M0 | 独立 |
| B4 | Slash/penetration fallback 限量或下线 | P0 | 回填覆盖率检查 | 独立 |
| A | Dashboard/审计计数/渗透率读路径/Top聚合 | P1 | M0, B4, 聚合方案(if any) | 独立lane，可并行其他页面 |
| B | Sessions查询/分页/索引/slash合并 | P1 | M0 | 独立lane |
| C | People消息/Slash/分页/freshness | P1 | M0 | 独立lane，但与B共享repository，需协调 |
| D | Projects/ModelsTools 快照/扫描合并/预聚合 | P1（数据证实后） | M0；若用共享预聚合则依赖F | 独立lane |
| E | Analysis/Report Top usage/后台连接争用 | P1（如后台争用是根因） | M0 | 独立lane |
| F | 事件预聚合基础设施（高维、distinct、回填、迟到、双读） | P1（如证据支持做） | M0；服务A/C/D，需集中拥有schema与口径 | 基础设施lane，与页面lane可并行设计，实施先落schema+聚合器，再接页面 |
| G | Session消息排序物化列、归因repo归一化 | P2 | M0 + 回填/索引方案 | 独立迁移lane |

### 3.3 并行规则（避免共享资产冲突）

- **集中拥有者**：`QueryBudgetConfig` / `ConsoleQueryBudgetFilter` / `TtlSingleFlightCache` / Hikari 配置、共享 Repository、schema migration 由指定 owner 统一整合；不要多lane同时改同一共享层。
- **先接口后并行**：预聚合 schema / 指标口径 / cache key 先冻结，再并行开发读路径与回填。
- **迁移串行**：`ALTER TABLE`、大索引、大回填按运维窗口串行执行；使用可恢复、可限速的小批次。
- **同 endpoint 不双路盲改**：查询重写与预聚合先选定路径；如做 dual-read，对账开关由一个 owner 管理。
- **前端与后端并行**：先冻结 API 契约与 fixture，再分别实现；count/page-size/active_only 等行为改动需同步验收。
- **测试并行**：单元测试不依赖真实 MySQL；数据库集成/压测共用受控环境时排队运行，避免互相污染测量。

### 3.4 建议执行顺序

1. M0 与 B3/B4 立即启动（互不依赖，收益高、改动小）。
2. B1/B2 与 M0 并行，先在单个只读 endpoint 验证预算/取消/loader等待。
3. M0 输出Top清单后，按数据决定 A/B/C/D/E 是否进入P1，以及预聚合是否必要。
4. F 若启动，先完成口径/存储设计评审，再进行schema与聚合器，再接各页面读路径。
5. 每个 work package 独立灰度；不要等所有工作包完成后一次性上线。


---

## 4. TDD 实施策略

### 4.1 总原则

所有 work package 按以下顺序推进：

1. **锁定现有口径**：先用当前实现生成基线（指标、分页、排序、边界条件、空数据行为）；无法解释的现有行为先标为「待确认」，不直接当作新口径。
2. **先写会失败的测试**：新预算、取消、缓存等待、预聚合、分页、限窗等行为先写测试；不要在实现之后只补「会通过」的断言。
3. **最小实现到绿**：只写足以让测试通过的实现，不顺带做无关重构；优化提交与行为变更提交分开。
4. **对账而非只测性能**：所有读路径替换都要与旧路径做同输入对账；改变口径必须显式审查。
5. **性能测试分层**：普通 CI 不跑长压测；持久基线放专门 perf lane，数据规模、实例规格、并发和缓存状态固定并记录。

### 4.2 测试金字塔与数据库要求

- **纯单元测试**：窗口/区间边界、target 白名单、缓存 key、single-flight、deadline 扣减、聚合折叠、空值。用 fake clock / 可控 executor，避免 sleep。
- **真实 MySQL 集成测试**：SQL 形态、`MAX_EXECUTION_TIME`、锁等待、取消、连接归还、事务回滚、JSON/方言差异、索引与执行计划。关键性能行为不能用 H2 代替。
- **契约测试**：分页字段、total/page 语义、错误码、超时提示、审计白名单；前后端同步更新。
- **并发测试**：连接池/statement cancel/single-flight 使用 latch/Barrier 等可控同步，不用随机 sleep。
- **性能门禁**：独立 perf 环境固定数据量、硬件、并发、缓存冷热；记录执行计划和 P50/P95/P99/max，避免把秒级阈值塞进单元测试。

### 4.3 按工作包的先测清单

**请求预算 / 取消**

- 预算跨 Service/Repository 正确传递；子线程/异步任务不丢失或泄漏。
- 剩余 deadline 转为 statement timeout；多条 SQL 共享预算；超时/取消后线程上下文清理。
- 真实 MySQL 上 SQL 被取消、连接可复用、事务回滚；测试覆盖未执行/执行中/执行结束三个时点。
- httprequest 客户端断开是否取消（若支持）；若不支持，行为文档明确。
- cache single-flight 等待超时不误取消共享 loader；loader 自身超时/失败不卡死后续请求。

**预聚合**

- 同一批原始数据全量聚合与增量聚合相等；upsert 幂等；迟到事件可修正；跨日/跨会话去重语义和误差已验证。
- active target、invalid_reason、时间半开区间、消息角色、token delta 等口径一致。
- 今日重算、昨日重算、回填、重复投递、乱序事件测试通过。
- 双读对账报告包含差异样本；可一键切回旧路径。

**Sessions 列表**

- overlap UNION 不重复返回跨边界会话；排序稳定；过滤/active types/invalid/include 等价。
- count 与列表语义一致；keyset 分页不漏不重。
- page size 上限、窗口跨度限制有明确错误/截断行为。

**Dashboard / People / Projects / ModelsTools**

- 新旧路径在同窗口、同筛选、同 active types 下指标一致；空窗/单事件/跨日/重复事件/invalide 会话具备用例。
- 缓存 miss/hit/stale/single-flight 行为可测，错误不会污染缓存。
- 后台聚合和前台读并发不造成错误结果。

**Analysis / 报告**
- Top usage 批量化结果等价，SQL 数不随员工数线性增长。
- LLM 等待不持有 DB 事务；报告限并发和排队状态可见；失败可恢复。

### 4.4 每个 work package 的 Red–Green–Done 定义

- Red：先提交测试，证明旧实现无法满足目标；性能/并发问题要有可重复失败用例。
- Green：只做让测试通过的最小实现；涉及口径变化需单独审查。
- Done：功能测试、MySQL 集成测试、对账、性能基线、回退路径、监控与回滚演练全部通过。


目标：先防止慢查询拖垮其他请求，再追求根本提速。



## 5. Phase 1：快速止血（1–2 天）

目标：先防止慢查询拖垮其他请求，再追求根本提速。

### 5.1 请求预算设计（先设计再编码）

需要明确：

- **预算覆盖**：DB、连接池等待、缓存 loader 等待，是否包含 LLM、序列化、网络；
- **传递方式**：请求上下文如何跨线程传播；
- **执行点**：每条 SQL 剩余预算如何变成 query timeout / MAX_EXECUTION_TIME；
- **取消方式**：如何找到当前 Statement 并 cancel，连接如何回收；
- **缓存 single-flight**：一个请求超时不能随意 cancel 共享 loader；需要定义等待者超时与加载者生命周期；
- **响应码**：超时返回 50401 还是 503，前端如何提示；
- **异步任务**：POST 管理端重任务必须 job 化，不能靠 HTTP 等。

建议先做设计说明+最小实现验证（一个 endpoint + 真 MySQL timeout 测试），不要一口气全端点铺开。

### 5.2 立即措施

- 限制窗口跨度、page size、明细 limit；大窗口聚合走异步或预聚合，避免硬撑；
- `TtlSingleFlightCache` 等待增加超时，热 key 增加 stale-while-revalidate；
- `/admin/aggregate-range`、baseline backfill 改异步任务，限制区间和批次；
- Slash 回退查询分批+LIMIT，尽快完成回填并下线正文回算；
- penetration-check legacy 改抽样/离线；主路优先只读归因表，回填未完成时明确显示降级状态；
- 报告生成、回填、LLM 独立并发上限，避免挤占控制台连接。

每项需写清：行为变化、回退开关、监控指标、验收方式。

---

## 6. Phase 2：结构性提速（按证据拆 work package）

> 每个 work package 独立评审、独立灰度、独立回滚。工期不得用一个总数覆盖所有工作。

### WP-A Dashboard / Top 聚合

证据目标：窗口扫描成本、distinct/Group By 成本、缓存 miss 比例。

方案候选：

- 按日预聚合事件指标；
- Top 拆分与主聚合并为一次查询或同源预聚合；
- 审计计数改状态索引/状态摘要；
- 渗透率主路只读 `git_commit_attribution`，legacy 仅离线对照。

验收：30 天窗口、缓存 miss、后台并发下 P95/P99 达标，指标对账通过。

### WP-B Sessions 列表

证据目标：overlap OR、count、分页、slash JSON 合并的真实成本。

候选：

- overlap UNION（要去重、排序、count 同步验证）；
- 复合索引；
- keyset pagination / 去精确 count；
- page size 上限；
- slash 统计预计算或异步；
- 窗内 token/message 预聚合。

验收：常用筛选组合下稳定命中索引，翻页成本不随页码增长，前后端契约同步修改。

### WP-C People

证据目标：消息统计、Slash 回退、全员 daily_summary 加载、freshness 探针成本。

候选：

- 问答数/Slash 数纳入 daily_summary；
- Slash fallback 分批限量；
- 员工列表服务端分页；
- 详情 Top 按用户+窗口一次查询或预聚合；
- freshness 探针合并/限窗口。

验收：员工数、窗口长度、消息量增长时耗时增长可接受，指标口径对账。

### WP-D Projects / ModelsTools

证据目标：snapshot miss、详情重复扫描、模型分布/热力图整窗 GROUP BY、Slash 回退。

候选：

- snapshot 异步刷新+stale；
- 项目维度预聚合；
- 详情扫描合并；
- 模型×日期预聚合，distribution/heatmap 共享结果；
- Slash 排行预计算或限量回退。

### WP-E Analysis / 报告

证据目标：N+1 Top usage、全窗口会话加载、LLM 等待、DB 连接争用。

候选：

- Top usage 按用户聚合批量化；
- 窗口会话分批；
- 报告排队/限并发；
- LLM 调用不持有 DB 事务/连接；
- 后台任务语句/事务超时。

验收：报告生成期间控制台 P95/P99 仍达标，连接池不打满，任务失败可恢复。

### WP-F 预聚合与 distinct 决策门

预聚合之前必须回答：

1. 指标是否可按日/维相加？
2. distinct 是否要求精确？
3. 数据是否迟到/跨天/改历史？
4. 高基数维度组合是否有价值？

若需精确 distinct，优先考虑可合并的明细桥表（session/day/user），并评估其成本；若采用近似算法，必须写清允许误差和验收口径，不得悄悄改变现有指标定义。

新增预聚合表必须有：回填、幂等 upsert、迟到处理、双读对账、切流开关、回滚预案。

---

## 8. 验证与上线

### 8.1 指标验收

- 常用页面在约定数据规模/并发下 P95/P99 达标，不出现超过前端 timeout 的长尾；
- 前端 15s 超时不触发；
- 不再整窗扫大表，EXPLAIN/实际执行计划证明命中预聚合或索引；
- SQL 数不随员工数/项目数线性增长；
- 回退路径受批量/limit 约束，legacy 不在线全量跑；
- 后台重负载期间控制台 P95/P99 与连接池指标仍达标；
- 指标口径与旧实现逐项对账，允许的近似误差有书面记录。

### 8.2 必测场景

- 缓存 hit/miss、single-flight 等待、切窗取消；
- 大窗口、大 page size、长会话、大 JSON；
- 报告生成+回填+控制台并发；
- 超时后 DB 是否停止工作、连接是否归还；
- 预聚合延迟/回填中行为；
- 切流回退与双读对账；
- `./gradlew test`、`cd agent && go test ./...`、`./scripts/check-consistency.sh`。

### 8.3 灰度

1. 先只读预聚合/双写，旧路径保留；
2. 对账后小流量切读；
3. 监控 slow requests、连接池、50401、ingest 延迟；
4. 回退开关与回滚步骤经过演练；
5. 下线 legacy 前先确认数据覆盖率与回填完成。

---

## 9. 通过标准

本计划可进入实施的条件：

- Phase 0 有安全、可复现的 Top SQL 证据；
- 每个 work package 可独立验收和回滚；
- 请求预算的跨线程/取消语义已设计验证；
- distinct 精确/近似选择有明确决策；
- 性能验收包含 P99/max、超时率、缓存 miss、后台负载；
- 指标口径与前端/API 行为变化获得确认。

---

## 10. 风险

- 预聚合口径不一致、迟到数据、历史重算；
- 新索引写入/磁盘/DDL 成本；
- 分页/count 改变前端契约；
- single-flight 超时与 stale-while-revalidate 的并发语义；
- 去掉回退路径导致数据缺失；
- 报告限并发延长排队，需要可见任务状态；
- SQL 语句超时可能不覆盖存储过程、锁等待、某些 native query，需真 MySQL 验证。
