-- =====================================================================
-- BidPulse · 实时竞价广告投放引擎 · 全新库 baseline 建表脚本
-- =====================================================================
-- ⚠ 本文件只用于「全新的空库」：它包含 DROP TABLE，会清掉同名业务表的数据。
--   已有数据的库（本机 demo / 测试 / 生产）不要执行本文件，
--   请按顺序执行 sql/migrations/ 下的迁移脚本（见 sql/migrations/README.md）。
--
-- 执行方式（MySQL 客户端，库名 bidpulse，对应 docker-compose.yml 的 MYSQL_DATABASE）：
--   docker exec -i bidpulse-mysql mysql -uroot bidpulse < sql/all-schema.sql
--   或（宿主已装客户端，项目根目录）：
--   mysql -h127.0.0.1 -uroot bidpulse < sql/all-schema.sql
--   集成测试库（必须是 *_it 库）：
--   tools/init-it-db.sh
--
-- 结构说明：
--   本文件整合 M0 核心业务表 + M6 旁路消费表 + Outbox 表，共 9 张业务表 + 1 张迁移记录表。
--   原 schema.sql / m6-counter-schema.sql 对 billing_event、bid_stat_hourly
--   存在双重定义且结构冲突（schema.sql 版本与消费代码不匹配，会导致
--   BillingReconConsumer / HourlyPreaggConsumer 报 bad SQL grammar）。
--   本文件以「与消费代码匹配」的版本为准。
--   旧的三个分散文件（schema.sql / m1_indexes.sql / m6-counter-schema.sql）
--   初始化时不要再单独执行，只用本文件。
--
-- 与迁移的关系：
--   本 baseline 已包含 sql/migrations/ 下 20261105_01 ~ 08 的全部结构变更，
--   并在 schema_migration 中记录这些版本；因此全新库执行完本文件后，
--   再跑迁移脚本只会命中「已存在则跳过」分支，不会重复改结构。
-- =====================================================================

-- 数据库需由调用方预先创建（docker-compose / CI services 会创建 bidpulse），
-- 并通过命令末尾的库名指定目标库，例如：
--   mysql -uroot bidpulse < sql/all-schema.sql
--   mysql -uroot bidpulse_it < sql/all-schema.sql

-- ---------------------------------------------------------------------
-- 0. schema_migration · 迁移记录（append-only）
--    全新库由本文件创建并写入 baseline 已包含的版本；
--    存量库由 sql/migrations/00000000_00_bootstrap.sql 创建。
--    注意：本表不使用 DROP TABLE，重复执行 baseline 也保留历史记录。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS schema_migration (
  version     VARCHAR(32)  NOT NULL COMMENT '迁移版本号，如 20261105_01',
  description VARCHAR(128) NOT NULL COMMENT '迁移说明',
  applied_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次执行时间',
  PRIMARY KEY (version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据库迁移记录（append-only）';

-- ---------------------------------------------------------------------
-- 1. ad · 广告主投放的广告（50 万行）
--    bid           DECIMAL(10,4) 单次展示出价（元）
--    daily_budget  DECIMAL(12,2) 日预算，离散档位
--    status        1在投 2暂停 3已耗尽（检索阶段需状态过滤）
--
--    idx_adv(advertiser_id) ——【管理端索引】服务 /admin/ad 的列表查询
--      （WHERE advertiser_id = ? ORDER BY id DESC）。
--      它不参与竞价检索，因此不改动 M1 baseline 下「ad 走主键 eq_ref」
--      的执行计划结论——「ad 不建索引」这条基线说的是检索路径。
--      借 InnoDB 二级索引隐含主键的特性，该索引可直接反向扫描满足倒序分页。
-- ---------------------------------------------------------------------
DROP TABLE IF EXISTS ad;
CREATE TABLE ad (
  id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '自增主键',
  advertiser_id INT UNSIGNED    NOT NULL COMMENT '广告主 ID',
  title         VARCHAR(128)    NOT NULL COMMENT '创意标题',
  creative_url  VARCHAR(255)    NOT NULL COMMENT '素材地址',
  category_code VARCHAR(32)     NOT NULL COMMENT '行业类目，Zipf 分布',
  bid           DECIMAL(10,4)   NOT NULL COMMENT '单次展示出价（元）',
  daily_budget  DECIMAL(12,2)   NOT NULL COMMENT '日预算，离散档位',
  status        TINYINT         NOT NULL DEFAULT 1 COMMENT '1在投 2暂停 3已耗尽',
  created_at    DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at    DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
  PRIMARY KEY (id),
  KEY idx_adv (advertiser_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='在投广告';

-- ---------------------------------------------------------------------
-- 2. ad_target · 定向条件倒排（500 万行）
--    dim_type: 1地域 2年龄段 3性别 4兴趣 5系统 6设备
--    M1 即在 ad_target 上建 idx_dim_lookup，承担「筛得准」；而 ad 表不建
--    「检索路径相关」的索引（承担「慢」，全表扫描基线）——
--    ad 上的 idx_adv 只服务管理后台查询，与检索路径无关，不违背该结论。
--
--    ① 倒排索引 (dim_type, dim_value, ad_id)：条件 → 广告（竞价检索用）
--      dim_type + dim_value 是定向倒排的两个条件列（等值前缀定位候选）
--      ad_id 是倒排指向的广告 ID，供 JOIN / 回表使用（覆盖索引）
--
--    ② 唯一键 uk_ad_dim (ad_id, dim_type, dim_value)：广告 → 条件（管理后台用）
--      · ad_id 在最左，支持 WHERE ad_id = ? 与 DELETE ... WHERE ad_id = ?
--      · 三列覆盖 SELECT dim_type, dim_value，查询无需回表
--      · 唯一约束顺手挡掉重复定向：Join 求交时同一广告会被重复放大，
--        「次高价」可能取到自己的重复行，二价退化成「自身出价」= 一价
-- ---------------------------------------------------------------------
DROP TABLE IF EXISTS ad_target;
CREATE TABLE ad_target (
  id        BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '自增主键',
  ad_id     BIGINT UNSIGNED NOT NULL COMMENT '广告 ID，关联 ad.id',
  dim_type  TINYINT         NOT NULL COMMENT '1地域 2年龄段 3性别 4兴趣 5系统 6设备',
  dim_value VARCHAR(64)     NOT NULL COMMENT '定向值，如 110000 / 25-30 / male / 数码科技',
  PRIMARY KEY (id),
  KEY idx_dim_lookup (dim_type, dim_value, ad_id),
  UNIQUE KEY uk_ad_dim (ad_id, dim_type, dim_value)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='定向条件倒排';

-- ---------------------------------------------------------------------
-- 3. bid_log · 竞价明细（1000 万行，M8 四轮调优主战场）
--    【可丢数据】走本地有界队列 + 批量刷盘，队列满允许丢弃低价值明细
--    无任何查询索引与分区，M8 逐轮加
-- ---------------------------------------------------------------------
DROP TABLE IF EXISTS bid_log;
CREATE TABLE bid_log (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '自增主键',
  request_id     CHAR(32)        NOT NULL COMMENT '竞价请求唯一 ID，幂等键',
  ad_id          BIGINT UNSIGNED          DEFAULT NULL COMMENT '胜出广告 ID，has_ad=0 时 NULL',
  advertiser_id  INT UNSIGNED             DEFAULT NULL COMMENT '胜出广告主 ID，has_ad=0 时 NULL',
  slot_code      VARCHAR(32)     NOT NULL COMMENT '广告位',
  region         VARCHAR(16)     NOT NULL COMMENT '地域编码',
  age            TINYINT                  DEFAULT NULL COMMENT '年龄，请求未提供（仅传 ageBucket）时为 NULL',
  gender         TINYINT         NOT NULL COMMENT '1男 2女 0未知',
  interests      VARCHAR(255)    NOT NULL DEFAULT '' COMMENT '兴趣标签，逗号分隔',
  candidate_cnt  INT             NOT NULL COMMENT '定向过滤前候选数，目标 100~200',
  match_cnt      INT             NOT NULL COMMENT '定向过滤后数量，目标 10~30',
  has_ad         TINYINT         NOT NULL COMMENT '1有广告 0空广告',
  win_bid        DECIMAL(10,4)            DEFAULT NULL COMMENT '胜出出价',
  pay_price      DECIMAL(10,4)            DEFAULT NULL COMMENT '实际扣费，M1 一价、M4 起二价',
  cost_ms        INT             NOT NULL COMMENT '竞价总耗时',
  candidate_cost INT             NOT NULL COMMENT '候选检索耗时，M2 优化核心指标',
  filter_cost    INT             NOT NULL COMMENT '定向过滤耗时',
  sort_cost      INT             NOT NULL COMMENT '排序耗时',
  bill_cost      INT             NOT NULL COMMENT '计费耗时',
  bid_at         DATETIME(3)     NOT NULL COMMENT '竞价时间，M8-3 按此字段做 RANGE 分区',
  trace_json     JSON                     DEFAULT NULL COMMENT '决策轨迹 JSON，仅控制台竞价写入；可采样、不参与对账',
  PRIMARY KEY (id),
  UNIQUE KEY uk_request (request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='竞价明细';

-- ---------------------------------------------------------------------
-- 4. billing_event · 计费事件（M6 旁路由 BillingReconConsumer 写入）
--    【不可丢数据】涉及金钱，走 Kafka + 消费端幂等落库
--    列结构必须与 BillingReconConsumer 的 INSERT 完全一致；
--    event_id 为主键（唯一键）支撑幂等；payload_hash 用于拒绝
--    「同一 event_id、不同载荷」的迟到重放改写金额。
-- ---------------------------------------------------------------------
DROP TABLE IF EXISTS billing_event;
CREATE TABLE billing_event (
  event_id       VARCHAR(64) NOT NULL COMMENT '事件唯一 ID，消费端幂等键',
  ad_id          BIGINT      NULL COMMENT '广告 ID，关联 ad.id',
  advertiser_id  INT         NULL COMMENT '广告主 ID，关联 ad.advertiser_id',
  pay_price      DECIMAL(12,4) NULL COMMENT '实际扣费',
  ts             BIGINT      NULL COMMENT '事件时间戳（毫秒）',
  payload_hash   CHAR(64)    NULL COMMENT '规范化载荷 SHA-256，用于拒绝迟到重放改写金额',
  PRIMARY KEY (event_id),
  -- 对账与冷启动重建都按「某广告某日」汇总消耗；没有该索引只能全表扫描
  KEY idx_ad_ts (ad_id, ts)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='M6 计费对账明细（消费端幂等落库）';

-- ---------------------------------------------------------------------
-- 5. bid_stat_hourly · 小时级预聚合（M6 旁路由 HourlyPreaggConsumer 写入）
--    数据源是 M6 的 hourly-preagg 消费组，非定时任务扫明细
--    列结构必须与 HourlyPreaggConsumer 的
--      INSERT INTO bid_stat_hourly(stat_hour, ad_id, impressions, spend)
--      ON DUPLICATE KEY UPDATE impressions=impressions+1, spend=spend+VALUES(spend)
--    完全一致；主键 (stat_hour, ad_id) 支撑 upsert 累加
-- ---------------------------------------------------------------------
DROP TABLE IF EXISTS bid_stat_hourly;
CREATE TABLE bid_stat_hourly (
  stat_hour    VARCHAR(16) NOT NULL COMMENT '整点小时（yyyy-MM-dd HH:00）',
  ad_id        BIGINT      NOT NULL COMMENT '广告 ID，与 stat_hour 组成主键支撑 upsert 累加',
  impressions  INT     NOT NULL DEFAULT 0 COMMENT '曝光数',
  spend        DECIMAL(14,4) NOT NULL DEFAULT 0 COMMENT '消耗',
  PRIMARY KEY (stat_hour, ad_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='M6 小时级曝光/消耗聚合';

-- ---------------------------------------------------------------------
-- 6. processed_event · 消费幂等去重（M6 三个消费组共用）
--    INSERT IGNORE 在 (event_id, grp) 已存在时返回 0 影响行数 → 消费者据此比对载荷：
--      指纹相同 = 正常重复投递，跳过；指纹不同 = 永久冲突，转 DLT，绝不静默丢弃。
--    grp 区分消费组：billing-recon / hourly-preagg / freq-antifraud
--
--    created_at + idx_created 供保留期清理（ProcessedEventCleaner 每日删除过期行）。
--    保留期必须不短于 Kafka 的 retention.ms（默认 7 天）：若 broker 重放历史消息时
--    去重记录已被清理，就会重复计费/重复聚合。
-- ---------------------------------------------------------------------
DROP TABLE IF EXISTS processed_event;
CREATE TABLE processed_event (
  event_id     VARCHAR(64) NOT NULL COMMENT '事件唯一 ID',
  grp          VARCHAR(32) NOT NULL COMMENT '消费组标识',
  payload_hash CHAR(64)    NULL COMMENT '规范化载荷 SHA-256；旧版记录为 NULL，消费时回填',
  created_at   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次处理时间，供保留期清理',
  PRIMARY KEY (event_id, grp),
  KEY idx_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='M6 消费幂等去重（按保留期清理）';

-- ---------------------------------------------------------------------
-- 7. ad_freq · 频次反作弊（M6 旁路由 FreqAntifraudConsumer 写入）
--    维度简化：m1-explore 线无 userId，按 ad_id 计数（功能模式，仅聚合维度简化）
--    列结构必须与 FreqAntifraudConsumer 的
--      INSERT INTO ad_freq(ad_id, cnt) VALUES(?,1) ON DUPLICATE KEY UPDATE cnt=cnt+1
--    完全一致
-- ---------------------------------------------------------------------
DROP TABLE IF EXISTS ad_freq;
CREATE TABLE ad_freq (
  ad_id  BIGINT NOT NULL COMMENT '广告 ID',
  cnt    INT    NOT NULL DEFAULT 0 COMMENT '曝光频次',
  PRIMARY KEY (ad_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='M6 广告曝光频次（反作弊用）';

-- ---------------------------------------------------------------------
-- 8. audit_log · 控制台/管理端写操作审计
--    只记录非 GET 请求与登录事件；actor/role 来自 Bearer token 认证结果。
--    审计写入是 best-effort：表不可用时业务不回滚，只打应用日志。
-- ---------------------------------------------------------------------
DROP TABLE IF EXISTS audit_log;
CREATE TABLE audit_log (
  id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  actor      VARCHAR(64)  NOT NULL COMMENT '操作人用户名；匿名操作记 anonymous',
  role       VARCHAR(32)  NOT NULL COMMENT '操作时角色：VIEWER/OPERATOR/ADMIN/ANONYMOUS',
  method     VARCHAR(8)   NOT NULL COMMENT 'HTTP 方法；登录事件记 LOGIN',
  path       VARCHAR(255) NOT NULL COMMENT '请求路径',
  status     INT          NOT NULL COMMENT '响应状态码',
  ip         VARCHAR(64)  NOT NULL COMMENT '客户端 IP（X-Forwarded-For 首跳优先）',
  detail     VARCHAR(512) NOT NULL DEFAULT '' COMMENT '查询串/登录用户名，不含密码',
  created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '记录时间',
  PRIMARY KEY (id),
  KEY idx_audit_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='控制台与管理端写操作审计';

-- ---------------------------------------------------------------------
-- 9. bid_event_outbox · 竞价事件 Outbox（先落库后投递，Kafka 故障不丢账）
--    中继按 id 升序发送，broker 确认后删除；event_id 唯一键挡住重复入箱。
-- ---------------------------------------------------------------------
DROP TABLE IF EXISTS bid_event_outbox;
CREATE TABLE bid_event_outbox (
  id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键；中继按 id 升序投递，保持同分区事件有序',
  event_id   VARCHAR(64)  NOT NULL COMMENT '竞价事件 ID；与消费端 processed_event 幂等键一致',
  part_key   VARCHAR(64)  NOT NULL COMMENT 'Kafka 分区键（adId 或 fallback），同一广告事件落同一分区严格有序',
  payload    MEDIUMTEXT   NOT NULL COMMENT 'BidEvent JSON，与原 Kafka 消息体逐字节一致',
  created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '入箱时间；Kafka 故障时用于观察堆积时长',
  PRIMARY KEY (id),
  UNIQUE KEY uk_outbox_event (event_id),
  KEY idx_outbox_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='竞价事件 Outbox：先落库后投递，Kafka 故障不丢账';

-- ---------------------------------------------------------------------
-- baseline 已包含的迁移版本（与 sql/migrations/ 一一对应）
-- 存量库执行迁移脚本时也会写入同样的记录；INSERT IGNORE 保证只记一次。
-- ---------------------------------------------------------------------
INSERT IGNORE INTO schema_migration(version, description) VALUES
  ('00000000_00', 'bootstrap: 迁移记录表'),
  ('20261105_01', 'bid_log.age 放宽为可空'),
  ('20261105_02', 'processed_event.created_at + idx_created'),
  ('20261105_03', 'billing_event.idx_ad_ts'),
  ('20261105_04', 'ad.idx_adv'),
  ('20261105_05', 'ad_target.uk_ad_dim'),
  ('20261105_06', 'audit_log 建表'),
  ('20261105_07', 'processed_event/billing_event payload_hash'),
  ('20261105_08', 'bid_log.trace_json 决策轨迹'),
  ('20261122_01', 'bid_event_outbox 建表（竞价事件先落库后投递）');
