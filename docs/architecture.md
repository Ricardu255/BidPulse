# 项目结构说明

> 目标：第一次打开仓库时，能在 10 分钟内知道「每个目录放什么、一次请求经过哪里、改一个功能该动哪些文件」。
>
> 运行方式、接口和配置见仓库根目录的 [`README.md`](../README.md)；这里只讲结构与边界。

---

## 1. 一分钟认识

BidPulse 是一个前后端分离的 RTB 竞价演示项目：

- **后端**：Spring Boot 单体，按「HTTP 边界 / 竞价领域 / 基础设施 / 定时任务 / 控制台 BFF」分层；
- **前端**：独立的 `console-ui/`，Vue 3 + Vite，只通过 `/console-api/v1` 访问后端；
- **数据**：MySQL 存广告与账单，Redis 存预算/频次，Kafka 承载异步计费事件；
- **认证**：控制台与 `/admin/**` 使用 RS256 双令牌（access 15 分钟无状态验签 + refresh 7 天 Redis 白名单，轮转单次有效）+ 角色；写操作与安全拒绝（401/403）写审计表。

---

## 2. 根目录

```text
bidpulse-engine/
├─ README.md                项目总览、快速开始、接口、配置、测试
├─ pom.xml                  Maven 后端构建
├─ docker-compose.yml       MySQL / Redis / Kafka 本地依赖
├─ src/
│  ├─ main/java/com/bidpulse   后端主代码
│  ├─ main/resources/          application.yml、MyBatis XML
│  └─ test/java/com/bidpulse   单元测试 + 集成测试
├─ console-ui/              独立前端工程（Vue 3 + Vite + Element Plus）
├─ sql/
│  ├─ all-schema.sql         全新库 baseline（8 业务表 + schema_migration）
│  ├─ migrations/            存量库 append-only 迁移（见 README）
│  └─ seed-demo.sql          轻量演示数据
├─ tools/                    造数、基准/压测、init-it-db.sh、check-secrets.sh
├─ data/                     本地生成的数据（gitignored，不入库）
├─ docs/                     文档
│  ├─ README.md              文档导航
│  ├─ architecture.md        本文件：结构与改动地图
│  ├─ 重构计划书.md          P0/P1/P2 记录与取舍
│  ├─ images/                README 截图
│  └─ local/                 本地深度文档（gitignored，不随仓库分发）
└─ .github/workflows/ci.yml  CI：密钥扫描 + 后端全量 + 冒烟 + 前端 lint/build/test/E2E + release-gate
```

### 目录职责边界

| 目录 | 放什么 | 不放什么 |
|---|---|---|
| `src/main/java/com/bidpulse/api` | HTTP controller、请求 DTO、统一响应/异常 | 业务计算、Redis/Kafka 细节 |
| `src/main/java/com/bidpulse/bid` | 竞价领域：检索、二价、预算裁决、兜底 | Controller、SQL 文本 |
| `src/main/java/com/bidpulse/infra` | MyBatis、Redis、Kafka、本地缓冲 | 业务编排 |
| `src/main/java/com/bidpulse/job` | 定时任务：复位、对账、DLT 重放、清理 | 在线请求逻辑 |
| `src/main/java/com/bidpulse/console` | 控制台 BFF：只读聚合 + 运维动作 | 竞价主链路 |
| `console-ui/src/views` | 页面级组合 | 可复用组件、HTTP 细节 |
| `console-ui/src/components` | 可复用 UI 块 | 页面路由、全局状态 |
| `sql/` | DDL 与轻量 seed | 运行时数据文件 |
| `tools/` | 可重复执行的脚本 | 业务代码 |

---

## 3. 后端包结构

```text
com.bidpulse
├─ api/                 HTTP 边界
│  ├─ controller/       BidController、AdAdminController、ConsumerAdminController
│  ├─ dto/              请求/查询参数
│  ├─ ApiResponse       统一响应
│  ├─ BizException      业务异常 + HTTP 状态码
│  └─ GlobalExceptionHandler
├─ bid/                 竞价领域
│  ├─ BidRequest/BidTrace 竞价请求/轨迹领域契约（不依赖 HTTP 包）
│  ├─ AdCandidateCache  定向签名 → 候选列表（TTL 抖动 + single-flight）
│  ├─ BidService        检索（先缓存） → 预算裁决 → 二价 → 兜底 → 事件入 Outbox
│  ├─ BidTraceBuilder   控制台决策轨迹（候选裁决/兜底原因/耗时），包内可见
│  ├─ PricingPolicy     纯函数：二价、最小加价、分单位量化
│  ├─ FallbackAdProvider 三级兜底缓存
│  └─ TargetingResolver 年龄段/性别等请求参数归一化
├─ admin/               广告管理服务（CRUD + 预算同步）
├─ auth/                登录、token、角色、安全过滤链
├─ audit/               审计（写操作 + 安全拒绝）
├─ console/             控制台 BFF
│  ├─ api/              /console-api/v1 controller（只依赖 query/command/BFF 边界）
│  ├─ command/          运维写动作（DLT 重放/对账等）+ IdempotencyService + Kafka 暂停恢复
│  ├─ query/            只读聚合（概览、Kafka lag、DLT 浏览、数据浏览、决策轨迹回看）
│  ├─ dto/              控制台响应模型（含 Kafka 消费组视图）
│  └─ config/           CORS 等控制台装配
├─ event/               Kafka 事件契约（BidEvent）
├─ recon/               预算对账结果存储（job 与 console 共用）
├─ infra/
│  ├─ persistence/      AdMapper、AuditLogMapper
│  ├─ redis/            BudgetService（编排）+ BudgetLuaScripts（Lua）
│  │                    + BudgetReader（只读）+ BudgetWarmup（预热）
│  │                    + BudgetKeys / BudgetAmounts
│  ├─ kafka/            发布器、消费模板、三个消费组、DLT 错误处理
│  ├─ buffer/           竞价明细 / 耗尽状态本地缓冲
│  └─ health/           Actuator 健康状态只读探针
├─ breaker/             熔断门（Sentinel + local 基线）
├─ job/                 BudgetKeyCleaner、BudgetResetJob、BudgetReconJob、
│                       DltReplayJob、ProcessedEventCleaner
├─ config/              BidPulseProperties + Kafka/Redis/AdminClient 装配
└─ entity/              ad / bid_log 等持久化实体
```

### 一条 `/bid` 请求的归属

```text
BidController
  → BidService（编排）
     → AdMapper.findCandidates（检索）
     → BudgetService.deduct（Redis Lua 原子预算 + 频次）
     → PricingPolicy（二价）
     → FallbackAdProvider（失败收敛）
     → BidEventOutboxBuffer + BidDetailBuffer（异步旁路）
```

排查时优先看 `BidService` 的编排顺序；定价只改 `PricingPolicy`；预算/频次先看 `BudgetService` 的流程，Lua 在 `BudgetLuaScripts`，key 在 `BudgetKeys`。

---

## 4. 前端结构

```text
console-ui/src
├─ api/
│  ├─ client.ts          fetch 封装、401 跳登录、错误映射
│  ├─ console.ts         控制台 REST 调用
│  ├─ auth.ts            登录调用
│  ├─ idempotency.ts     写操作幂等键生成（crypto.randomUUID + 降级）
│  ├─ types.ts           响应类型（含 BidTrace）
│  └─ mocks/             mock 模式的接口数据（按域拆分）
├─ auth.ts               token/角色状态（sessionStorage）
├─ router.ts             路由 + 登录/角色守卫
├─ views/                页面：概览、竞价、广告、预算、运维、数据、实验、审计、登录
├─ components/           页面内可复用块（ads/ops/overview）+ BidTraceTimeline + StaleNotice
├─ composables/          usePolling（不重叠/最新优先/陈旧标记）、useAsyncAction、useDirtyForm
├─ styles/               base / components / pages 三段式 CSS
└─ e2e/                  Playwright 端到端
```

前端只访问 `/console-api/v1`；Vite 开发态代理到 8080，生产态可用 `VITE_API_BASE` 指向独立后端。

---

## 5. 三条数据流

### 5.1 同步竞价

```text
流量方 → POST /bid → BidController → BidService
  → MySQL 候选
  → Redis Lua（频次 + 预算 + 扣减）
  → 二价计费
  → 兜底（任何失败）
  → 返回 + 事件入 Outbox（中继 → Kafka）
```

### 5.2 控制台读/写

```text
前端 → /console-api/v1/** → TokenAuthFilter → controller
  → query/ 只读聚合（概览、预算、Kafka、DLT、数据、决策轨迹）
      → consoleReadJdbcTemplate（bidpulse-console-reader 只读池，默认上限 4）
      → 概览 5 个聚合查询共享一个 REPEATABLE_READ 只读快照事务
  → command/ 运维写动作（重放、对账、暂停消费，走主池）
      → IdempotencyService：Idempotency-Key → Redis SET NX PX（10 分钟）
  → AuditLogFilter 记录写操作；SecurityConfig 记录 401/403 拒绝
```

控制台竞价 `POST /console-api/v1/bids` 走 `BidService.bid(req, true)`：同步返回
`data.trace`，同时把轨迹序列化进 `bid_log.trace_json`（异步明细管道）。外部
`POST /bid` 走 `bid(req)`，不构建轨迹。

### 5.3 异步计费

```text
billing-event / hourly-preagg / freq-antifraud 三个消费组
  → 规范化载荷 SHA-256 指纹
  → processed_event(event_id, grp, payload_hash) 幂等
       · 同指纹 → 正常重复投递，跳过并 ack
       · 不同指纹 → BidEventPayloadConflictException → DLT
  → billing_event（自存 payload_hash，拒绝迟到重放改写金额）
  → bid_stat_hourly / ad_freq
  → 失败指数退避 → DLT → DltReplayJob 限量重放
```

---

## 6. 改功能时看哪里

| 想改什么 | 先看 | 备注 |
|---|---|---|
| 二价规则、最小加价 | `bid/PricingPolicy` | 纯函数，优先补单测 |
| 预算/频次原子逻辑 | `infra/redis/BudgetService` + `BudgetLuaScripts` | Lua 是权威；key 约定看 `BudgetKeys` |
| 候选检索 SQL | `infra/persistence/AdMapper` + XML | 注意热路径超时与索引基线 |
| 兜底行为 | `bid/FallbackAdProvider` | 三级缓存/退避，不是简单静态常量 |
| Kafka 重试/DLT | `infra/kafka` + `job/DltReplayJob` | 位点与幂等语义不要混 |
| 计费幂等/载荷冲突 | `infra/kafka/AbstractBidEventConsumer` + `BidEventPayloadHash` | 同 eventId 不同载荷必须转 DLT，不能覆盖账单 |
| 数据源/只读池 | `config/DataSourceConfig` | 主池 `@Primary`；只读池不注册第二个事务管理器 Bean |
| 定时任务 | `job/` | `@Scheduled` 与配置项在 `application.yml` |
| 控制台只读接口 | `console/query` + `console/api` | 走 `consoleReadJdbcTemplate`，避免把聚合写进 controller |
| 控制台数据浏览 | `console/query/ConsoleDataQueryService` + `console/api/ConsoleDataController` | 表名白名单、列与排序固定、过滤值全参数化；controller 不碰 SQL |
| 控制台运维写操作 | `console/command` + `console/api` | 需要角色校验与审计；新增写接口记得接 `IdempotencyService` |
| 决策轨迹 | `bid/BidTraceBuilder` + `console/query/ConsoleBidTraceService` | 只允许控制台入口采集；候选封顶 10 条，禁止加用户上下文 |
| 登录/角色 | `auth/` | 密码从环境变量注入 |
| 审计 | `audit/` + `sql/all-schema.sql` | 表缺失时只打日志 |
| 前端页面 | `console-ui/src/views` | 数据请求放 `api/console.ts` |
| 前端轮询 | `console-ui/src/composables/usePolling.ts` | 用 `isCurrent()` 丢弃过期响应，别在页面里自己 setInterval |
| 前端可复用块 | `console-ui/src/components` | 不要在这里做路由跳转 |
| 建表/索引 | `sql/all-schema.sql`（全新库）、`sql/migrations/`（存量库） | baseline 含 `DROP TABLE`，不能用于升级 |

---

## 7. 测试布局

```text
src/test/java/com/bidpulse
├─ *Test                   不依赖中间件的单元测试
├─ BidFlowTest             真连 MySQL + Redis + Kafka 的端到端
├─ admin/                  AdAdminService、事务回滚/提交
├─ auth/                   登录、角色矩阵、安全过滤链
├─ audit/                  审计过滤
├─ config/                 配置绑定/校验、生产密钥守卫、Kafka 重试、时区
├─ console/                控制台 REST 契约、查询、数据浏览、轨迹回看、幂等键、CORS、只读池与概览快照
├─ architecture/           ArchUnit 分层规则
├─ quality/                迁移约定与源码卫生
├─ testsupport/            IntegrationTestGuard、IntegrationDataSourceGuard、@BidPulseIntegrationTest
├─ infra/redis/            预算 Lua、冷启动重建、频次
├─ infra/kafka/            消费模板错误分类、载荷指纹、计费冲突真库集成测试
└─ job/                    预算对账、DLT 重放
```

- 默认 `mvn test` 只跑无中间件用例（`@Tag("integration")` 被 surefire 排除）；
- 集成测试统一用 `@BidPulseIntegrationTest`：必须 `BIDPULSE_IT=true`，且 JDBC 指向 `*_it`、Redis 用 `1..15`、Kafka 主题以 `bidpulse_it_` 开头；`-Pfull-tests` 下缺少开关会直接失败；
- `mvn test -Pfull-tests` 跑全量；测试库用 `tools/init-it-db.sh` 初始化；
- 前端：`npm run lint`、`npm test`、`npm run test:e2e`；
- 真实后端 E2E 需要 `E2E_BASE_URL` + `E2E_USERNAME` / `E2E_PASSWORD`。

### 7.1 分层与仓库守卫

约定不靠口头记忆，能自动检查的都落成测试或构建插件：

| 检查 | 位置 | 拦截什么 |
|---|---|---|
| ArchUnit 分层规则 | `architecture/ArchitectureRulesTest` | 热路径依赖控制台/身份模块、controller 碰 JDBC/持久化、DTO 依赖服务层、query 与 command 互相依赖、字段 `@Autowired`、controller 被反向引用 |
| 迁移约定 | `quality/MigrationConventionTest` | 文件名不合规、版本重复、漏写 `schema_migration`、baseline 种子/README 版本表漂移、破坏性 SQL |
| 源码卫生 | `quality/SourceHygieneTest` | 生产代码出现 `System.out/err`、`printStackTrace` |
| 构建环境 | `maven-enforcer-plugin` | JDK < 17、Maven < 3.8、pom 重复依赖声明 |
| 覆盖率 | `jacoco-maven-plugin` | 整体行/分支覆盖、核心包行覆盖跌破基线 |
| 静态缺陷 | `spotbugs-maven-plugin` | 空指针、资源泄漏、并发误用等 Medium 及以上真实缺陷 |
| 依赖升级 | `.github/dependabot.yml` | Maven / npm / GitHub Actions 依赖长期漂移 |
| 真实链路 | CI `console-e2e-live` | 登录、Vite 代理、鉴权、竞价链路与种子数据串不起来 |
| 换行策略 | `.gitattributes` | Windows `core.autocrlf` 造成的整文件 CRLF 差异 |

新增规则前先确保现有代码满足；不要让规则长期 `@Disabled`。

---

## 8. 推荐阅读顺序

1. 根目录 [`README.md`](../README.md)：先跑起来，知道项目解决什么问题；
2. 本文件：知道目录边界与改动入口；
3. `docs/local/项目学习指南.md`：按 3 天路线理解主链路；
4. `docs/local/项目知识文档.md`：深挖设计取舍、实测口径、面试问答；
5. `docs/local/数据库设计说明.md`：表结构、索引与数据量；
6. [`重构计划书.md`](重构计划书.md)：看已经做过什么、哪些明确后置。

> `docs/local/` 是本地深度文档，`.gitignore` 不随仓库分发；仓库内以 `README.md`、本文件、`docs/重构计划书.md` 为准。

---

## 9. Demo 边界与生产化清单

当前按**单实例、单 Broker、无 Redis 持久化**设计，这是刻意取舍，不是隐藏的生产承诺。

| 维度 | 当前 | 生产化动作 |
|---|---|---|
| 应用实例 | 单 JVM | 多实例 + 负载均衡；`@Scheduled` 任务加分布式锁/leader election |
| 实例内状态 | 熔断器、预热集合、明细队列、对账报告、兜底缓存 | 共享化或加跨实例失效；预算正确性仍以 Redis Lua + DB 账单为准 |
| Kafka | 1 Broker，RF=1 | ≥3 Broker，RF=3，`min.insync.replicas=2`，`acks=all` |
| Redis | 无 AOF/RDB | AOF everysec / RDB + 主从/Sentinel；Cluster 需 hash tag |
| 鉴权 | 本地账号 + RS256 双令牌（refresh 白名单可撤销） | 企业 SSO/MFA、登录限流、密钥轮转、审计保留策略 |
| 配置/密钥 | 环境变量注入；`@Validated` 启动校验；`prod` 缺密钥拒绝启动 | 接入 Vault/KMS/云 Secret Manager，密钥轮换与最小权限 |

**面试口径**：应用层的一致性机制（Lua、幂等、DLT、对账）与基础设施高可用是两层问题；当前项目只证明前者。不要把 demo 说成“分布式高可用”。
