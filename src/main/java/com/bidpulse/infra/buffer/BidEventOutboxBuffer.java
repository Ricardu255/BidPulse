package com.bidpulse.infra.buffer;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.event.BidEvent;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 竞价事件 Outbox 缓冲（M10 · 计费事件不可丢的落库层）。
 *
 * <p><b>与 {@link BidDetailBuffer} 的关键差异</b>：明细是「可丢、可采样」数据，队列满直接丢；
 * 计费事件丢了会少记账，<b>绝不能丢</b>。所以队列满时的兜底不是丢弃，而是
 * <b>同步 INSERT</b>——用一次罕见的单条写（约 1ms，带连接借还）换掉「丢账」这个不可接受的后果。
 * 队列容量（默认 20000）按正常流量的瞬时峰值设计，同步兜底只在极端突发 + 刷盘停滞时出现。
 *
 * <p><b>数据流</b>：主链路 {@code enqueue()}（µs 级 offer）→ 骨架线程攒批
 * → 批量 {@code INSERT IGNORE INTO bid_event_outbox}（uk_event_id 幂等）
 * → 中继任务 {@code BidEventOutboxRelayJob} 轮询发 Kafka 后删除。
 * Kafka 故障期间事件只在本表堆积，恢复后续传。
 *
 * <p><b>序列化失败不可整批报废</b>：JSON 写不出的事件是永久毒丸，逐条 try-catch，
 * 失败的单独计数跳过（自家类型序列化失败属于程序 bug，暴露指标而非重试）。
 */
@Slf4j
@Component
public class BidEventOutboxBuffer implements InitializingBean, DisposableBean {

    /** 队列满时同步兜底写入的观测指标 */
    static final String SYNC_FALLBACK_METRIC = "bidpulse.outbox.enqueue.sync-fallback";
    static final String SERIALIZE_FAILURES_METRIC = "bidpulse.outbox.serialize.failures";
    /** 批量刷盘失败（会保留批次重试）与同步兜底写库失败的观测指标 */
    static final String FLUSH_FAILURES_METRIC = "bidpulse.outbox.flush.failures";
    static final String SYNC_INSERT_FAILURES_METRIC = "bidpulse.outbox.enqueue.sync-fallback.failures";

    private static final String SQL =
            "INSERT IGNORE INTO bid_event_outbox (event_id, part_key, payload) VALUES (?,?,?)";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final BatchedFlusher<OutboxEntry> flusher;

    /** 队列里的最小单元：序列化推迟到刷盘线程，主链路只付出 offer 的成本 */
    record OutboxEntry(String eventId, String partKey, BidEvent event) {
    }

    public BidEventOutboxBuffer(JdbcTemplate jdbc,
                                ObjectMapper objectMapper,
                                MeterRegistry meterRegistry,
                                BidPulseProperties props) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        BidPulseProperties.Outbox cfg = props.getOutbox();
        // Outbox 是计费事件的「不可丢」路径：DB 抖动时保留批次退避重试，不能像明细那样丢弃
        this.flusher = new BatchedFlusher<>("bid-event-outbox-flusher",
                cfg.getQueueCap(), cfg.getBatchSize(), cfg.getFlushMs(),
                false, this::flushBatch, BatchedFlusher.FailurePolicy.RETRY_BATCH);
    }

    @Override
    public void afterPropertiesSet() {
        flusher.start();
    }

    @Override
    public void destroy() {
        flusher.shutdown();
    }

    /**
     * 主链路调用：把一条竞价事件写入 outbox（最终落 {@code bid_event_outbox} 表）。
     *
     * <p>正常路径是 µs 级 {@code offer()}；队列满（极端突发）时退化为同步 INSERT——
     * 慢的是这一次请求，丢的是账，两害相权取其轻。任何路径失败都不抛异常、
     * 不影响竞价返回，但会计入指标。
     */
    public void enqueue(BidEvent event) {
        String eventId = event.getEventId();
        try {
            OutboxEntry entry = new OutboxEntry(eventId,
                    event.getAdId() != null ? String.valueOf(event.getAdId()) : "fallback",
                    event);
            if (!flusher.tryEnqueue(entry)) {
                meterRegistry.counter(SYNC_FALLBACK_METRIC).increment();
                log.warn("outbox 队列已满，同步兜底写入 eventId={}", eventId);
                insertDirect(entry);
            }
        } catch (Exception e) {
            meterRegistry.counter(SYNC_INSERT_FAILURES_METRIC).increment();
            log.error("竞价事件写入 outbox 失败 eventId={}: {} - {}",
                    eventId, e.getClass().getSimpleName(), e.getMessage());
        }
    }

    /** 暴露给观测的计数（转发出骨架） */
    public long droppedTotal() {
        return flusher.droppedTotal();
    }

    public long flushedTotal() {
        return flusher.flushedTotal();
    }

    /** 批量落库动作：逐条序列化 + INSERT IGNORE，序列化失败的条目单独跳过 */
    private void flushBatch(List<OutboxEntry> batch) {
        List<Object[]> params = new ArrayList<>(batch.size());
        for (OutboxEntry entry : batch) {
            String payload;
            try {
                payload = objectMapper.writeValueAsString(entry.event());
            } catch (Exception e) {
                // 毒丸只跳过自己，不拖累整批；自家类型的序列化失败是程序 bug，用指标暴露
                meterRegistry.counter(SERIALIZE_FAILURES_METRIC).increment();
                log.error("竞价事件序列化失败（跳过该条）eventId={}: {}", entry.eventId(), e.getMessage());
                continue;
            }
            params.add(new Object[]{entry.eventId(), entry.partKey(), payload});
        }
        if (params.isEmpty()) {
            return;
        }
        // INSERT IGNORE + uk_outbox_event：崩溃恢复/重试导致的重复入箱静默跳过
        try {
            jdbc.batchUpdate(SQL, params);
        } catch (RuntimeException e) {
            meterRegistry.counter(FLUSH_FAILURES_METRIC).increment();
            throw e;
        }
    }

    /** 同步兜底：队列满时直接单条 INSERT（约 1ms）；异常由 enqueue 的 try-catch 统一兜住，不抛给主链路 */
    private void insertDirect(OutboxEntry entry) throws Exception {
        String payload = objectMapper.writeValueAsString(entry.event());
        jdbc.update(SQL, entry.eventId(), entry.partKey(), payload);
    }
}
