-- =====================================================================
-- 20261122_01 · bid_event_outbox（竞价事件 Outbox 建表）
-- =====================================================================
-- 背景：竞价事件原本在主链路 return 前直接 fire-and-forget 发往 Kafka，
--       Kafka 故障窗口内事件会丢失，只能靠 BudgetReconJob 对账发现「账对不上」，
--       却补不回那一行 billing_event。Outbox 把投递改为两段式：
--       ① 主链路只把事件 JSON 写进本表（内存缓冲攒批，溢出时同步兜底 INSERT）；
--       ② 中继任务轮询本表 → 带 acks=all 同步发 Kafka → 删除已确认的行。
--       Kafka 故障期间事件只在本表堆积，恢复后续传——「计费不丢账」
--       从「尽力而为 + 对账兜底」升级为「DB 至少一次 + 对账双保险」。
--
-- 幂等：表已存在时跳过（CREATE TABLE IF NOT EXISTS）。
--
-- 语义约定（与消费端幂等对齐）：
--   - uk_outbox_event 唯一键挡住同一 eventId 重复入箱；
--   - 中继在「发送成功后、删除前」崩溃会重投一次，由消费端 processed_event
--     的 (event_id, grp) 幂等拦截，绝不重复记账；
--   - 中继是单实例假设（与项目整体边界一致），多实例部署需要
--     FOR UPDATE SKIP LOCKED + 每行独立事务，见 BidEventOutboxRelayJob。
-- =====================================================================

CREATE TABLE IF NOT EXISTS bid_event_outbox (
  id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键；中继按 id 升序投递，保持同分区事件有序',
  event_id   VARCHAR(64)  NOT NULL COMMENT '竞价事件 ID；与消费端 processed_event 幂等键一致',
  part_key   VARCHAR(64)  NOT NULL COMMENT 'Kafka 分区键（adId 或 fallback），同一广告事件落同一分区严格有序',
  payload    MEDIUMTEXT   NOT NULL COMMENT 'BidEvent JSON，与原 Kafka 消息体逐字节一致',
  created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '入箱时间；Kafka 故障时用于观察堆积时长',
  PRIMARY KEY (id),
  UNIQUE KEY uk_outbox_event (event_id),
  KEY idx_outbox_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='竞价事件 Outbox：先落库后投递，Kafka 故障不丢账';

INSERT IGNORE INTO schema_migration(version, description)
VALUES ('20261122_01', 'bid_event_outbox 建表（竞价事件先落库后投递）');
