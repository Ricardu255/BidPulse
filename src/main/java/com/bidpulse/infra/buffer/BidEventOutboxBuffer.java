package com.bidpulse.infra.buffer;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.event.BidEvent;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 竞价事件 Outbox 缓冲（M10 · 计费事件不可丢的落库层）。
 *
 * <p><b>与 {@link BidDetailBuffer} 的关键差异</b>：明细是「可丢、可采样」数据，队列满直接丢；
 * 计费事件丢了会少记账，<b>绝不能丢</b>。所以队列满时的兜底不是丢弃，而是
 * <b>同步 INSERT</b>——用一次罕见的单条写（约 1ms，带连接借还）换掉「丢账」这个不可接受的后果；
 * 同步写库也失败时转本地落盘，待定时重放。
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
    /** 本地落盘兜底失败指标 */
    static final String SPILL_FAILURES_METRIC = "bidpulse.outbox.spill.failures";

    private static final String SQL =
            "INSERT IGNORE INTO bid_event_outbox (event_id, part_key, payload) VALUES (?,?,?)";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final BatchedFlusher<OutboxEntry> flusher;
    private final Path spillDir;

    /** 队列里的最小单元：序列化推迟到刷盘线程，主链路只付出 offer 的成本 */
    record OutboxEntry(String eventId, String partKey, BidEvent event) {
    }

    /** 落盘兜底文件内容：原样保留载荷、分区键与事件 ID */
    record SpillRecord(String eventId, String partKey, String payload) {
    }

    public BidEventOutboxBuffer(JdbcTemplate jdbc,
                                ObjectMapper objectMapper,
                                MeterRegistry meterRegistry,
                                BidPulseProperties props) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        BidPulseProperties.Outbox cfg = props.getOutbox();
        this.spillDir = Path.of(cfg.getSpillDir());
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
     * 同步写库失败时尝试本地落盘，稍后按事件 ID 重放。任何路径失败都不抛异常、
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

    /** 暴露给观测的计数 */
    public long flushedTotal() {
        return flusher.flushedTotal();
    }

    /** 批量落库动作：逐条序列化 + INSERT IGNORE，序列化失败的条目单独跳过 */
    private void flushBatch(List<OutboxEntry> batch) {
        List<Object[]> params = new ArrayList<>(batch.size());
        for (OutboxEntry entry : batch) {
            String payload;
            try {
                payload = serialize(entry);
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

    /** 同步兜底：只序列化一次，先直接写库；写库失败则转本地落盘 */
    private void insertDirect(OutboxEntry entry) throws Exception {
        String payload = serialize(entry);
        try {
            jdbc.update(SQL, entry.eventId(), entry.partKey(), payload);
        } catch (RuntimeException e) {
            meterRegistry.counter(SYNC_INSERT_FAILURES_METRIC).increment();
            log.warn("outbox 同步兜底写库失败，转本地落盘 eventId={}: {}", entry.eventId(), e.getMessage());
            spill(entry, payload);
        }
    }

    /** 落盘兜底：唯一临时文件写入后原子改名为 .json，文件名不携带事件 ID */
    private void spill(OutboxEntry entry, String payload) {
        Path tmp = null;
        try {
            Files.createDirectories(spillDir);
            tmp = Files.createTempFile(spillDir, "bp-outbox-", ".tmp");
            Path target = tmp.resolveSibling(tmp.getFileName() + ".json");
            Files.writeString(tmp, objectMapper.writeValueAsString(
                    new SpillRecord(entry.eventId(), entry.partKey(), payload)), StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 清理临时文件失败不覆盖原始落盘错误
                }
            }
            meterRegistry.counter(SPILL_FAILURES_METRIC).increment();
            log.error("outbox 本地落盘失败 eventId={}: {}", entry.eventId(), e.getMessage());
        }
    }

    /** 重放落盘文件：每轮最多 100 个，遇数据库故障立即停，仅删除成功写入的文件 */
    @Scheduled(fixedDelay = 5000)
    void retrySpilled() {
        if (!Files.isDirectory(spillDir)) {
            return;
        }
        int scanned = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(spillDir, "bp-outbox-*.tmp.json")) {
            for (Path file : stream) {
                if (++scanned > 100) {
                    break;
                }
                SpillRecord record;
                try {
                    record = objectMapper.readValue(
                            Files.readString(file, StandardCharsets.UTF_8), SpillRecord.class);
                } catch (JacksonException | CharacterCodingException e) {
                    quarantine(file);
                    continue;
                } catch (IOException e) {
                    log.error("outbox 落盘文件读取失败 {}: {}", file.getFileName(), e.getMessage());
                    continue;
                }
                if (record == null || record.eventId() == null || record.payload() == null || record.partKey() == null) {
                    quarantine(file);
                    continue;
                }
                try {
                    jdbc.update(SQL, record.eventId(), record.partKey(), record.payload());
                } catch (RuntimeException e) {
                    log.warn("outbox 重放遇数据库故障，停止本轮: {}", e.getMessage());
                    return;
                }
                try {
                    Files.delete(file);
                } catch (IOException e) {
                    log.error("outbox 已重放但删除落盘文件失败 {}: {}", file.getFileName(), e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("outbox 扫描落盘目录失败: {}", e.getMessage());
        }
    }

    /** 保留原文供人工修复，避免损坏文件反复占满每轮扫描名额。 */
    private void quarantine(Path file) {
        Path target = file.resolveSibling(file.getFileName() + ".invalid");
        try {
            Files.move(file, target);
            log.error("outbox 落盘事件无法解析，已隔离至 {}，请人工核查", target.getFileName());
        } catch (IOException e) {
            log.error("outbox 隔离失败，保留原文件 {}: {}", file.getFileName(), e.getMessage());
        }
    }

    private String serialize(OutboxEntry entry) {
        return objectMapper.writeValueAsString(entry.event());
    }
}
