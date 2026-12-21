package com.bidpulse.job;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.infra.kafka.BidEventPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Outbox 中继任务：把 {@code bid_event_outbox} 表里的事件发往 Kafka，确认后删除。
 *
 * <p><b>一轮的语义</b>：按 id 升序取一批 → 依次派发异步发送（{@link BidEventPublisher#sendAsync}）
 * → 按 id 顺序等待各自确认 → 只删除已确认的 id。正常路径下同一广告的事件按入箱顺序进入同一分区；
 * 但部分失败时，后续行可能先成功发出、失败行下一轮补发，因此<b>不保证故障场景下的严格顺序</b>。
 * 当前三个消费组都是幂等累加/插入，乱序不会破坏账务正确性。
 *
 * <p><b>为什么异步派发</b>：逐条同步 {@code get()} 的吞吐上限是「批次大小 / 单条 RTT」，
 * 单条确认 5ms 时只有约 130 条/s；并发派发后整批等待时间接近最慢一条的 RTT，
 * 不再随批次大小线性放大。等待确认阶段受 {@code send-timeout-ms} 约束；
 * 注意 {@code KafkaTemplate.send()} 是同步调用，broker 不可用时可能阻塞最多
 * {@code max.block.ms}（3s），整轮派发耗时会随批次条数放大。
 *
 * <p><b>失败处理</b>：任一行未确认就保留在表里，下一轮重试；仍按固定顺序等待，
 * 未确认行不会删除。已派发但未确认的行下一轮重投一次，由消费端 {@code processed_event}
 * 的 {@code (event_id, grp)} 幂等拦截。
 *
 * <p><b>投递语义</b>：至少一次。「发送成功后、删除前」崩溃会重投一次，
 * 由消费端幂等拦截；与「事件只丢不重」相比，这里选择了账务系统正确的方向。
 *
 * <p><b>边界（诚实标注）</b>：单实例假设。轮询→发送→删除不是原子操作，
 * 多实例并发部署会重复发送（仍被消费端幂等兜住，但浪费）甚至乱序；
 * 真要多实例需要 {@code SELECT ... FOR UPDATE SKIP LOCKED} + 每行独立事务。
 * 堆积量通过 {@code bidpulse.outbox.backlog} 指标暴露，持续增长说明 Kafka 链路故障。
 */
@Slf4j
@Component
public class BidEventOutboxRelayJob {

    private static final String SELECT_SQL =
            "SELECT id, part_key, payload FROM bid_event_outbox ORDER BY id LIMIT ?";
    private static final String DELETE_SQL = "DELETE FROM bid_event_outbox WHERE id IN ";
    private static final String COUNT_SQL = "SELECT COUNT(*) FROM bid_event_outbox";

    private final JdbcTemplate jdbc;
    private final BidEventPublisher publisher;
    private final BidPulseProperties props;

    /** 当前堆积量（每轮刷新），供 {@code bidpulse.outbox.backlog} gauge 读取 */
    private volatile long backlog = 0;

    public BidEventOutboxRelayJob(JdbcTemplate jdbc, BidEventPublisher publisher,
                                  BidPulseProperties props, io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.jdbc = jdbc;
        this.publisher = publisher;
        this.props = props;
        // backlog 是估算值（每轮一次 COUNT），只用于告警观察，不用于任何业务判断
        meterRegistry.gauge("bidpulse.outbox.backlog", this, j -> j.backlog);
    }

    /** fixedDelay：上一轮发完才开始下一轮，天然不重叠；initialDelay 等主题初始化 */
    @Scheduled(initialDelayString = "5000",
            fixedDelayString = "${bidpulse.outbox.relay-interval-ms:500}")
    public void relay() {
        int batchSize = props.getOutbox().getBatchSize();
        List<RelayRow> rows = jdbc.query(SELECT_SQL,
                (rs, i) -> new RelayRow(rs.getLong(1), rs.getString(2), rs.getString(3)),
                batchSize);
        if (rows.isEmpty()) {
            backlog = 0;
            return;
        }

        long timeoutMs = props.getOutbox().getSendTimeoutMs();
        // 1) 先并发派发整批：send() 只把消息交给 producer 缓冲区，立即返回 future
        List<PendingRow> pending = new ArrayList<>(rows.size());
        for (RelayRow row : rows) {
            pending.add(new PendingRow(row.id(),
                    publisher.sendAsync(row.partKey(), row.payload(), timeoutMs)));
        }

        // 2) 再按 id 顺序等待确认（各 future 已并发推进，总等待接近最慢一条而非求和）
        List<Long> sent = new ArrayList<>(rows.size());
        for (PendingRow p : pending) {
            if (await(p.future(), timeoutMs)) {
                sent.add(p.id());
            }
        }

        if (sent.size() < rows.size()) {
            log.warn("Outbox 中继本轮有 {} 行未确认，保留待下一轮重试（本轮已确认 {} 行）",
                    rows.size() - sent.size(), sent.size());
        }

        // 3) 只删除已经拿到 broker 确认的行
        if (!sent.isEmpty()) {
            jdbc.update(DELETE_SQL + placeholders(sent.size()), sent.toArray());
            log.debug("Outbox 中继本轮发送并清除 {} 行", sent.size());
        }
        backlog = countBacklog();
    }

    private static boolean await(CompletableFuture<Boolean> future, long timeoutMs) {
        if (future == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(future.get(timeoutMs, TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private long countBacklog() {
        try {
            Long n = jdbc.queryForObject(COUNT_SQL, Long.class);
            return n == null ? 0 : n;
        } catch (Exception e) {
            return -1; // 读取失败时上报 -1，与「确认无堆积」区分开
        }
    }

    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.append(')').toString();
    }

    private record RelayRow(long id, String partKey, String payload) {
    }

    private record PendingRow(long id, CompletableFuture<Boolean> future) {
    }
}
