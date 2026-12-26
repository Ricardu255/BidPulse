package com.bidpulse.job;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.infra.kafka.BidEventPublisher;
import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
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
 * {@code max.block.ms}（3s）。派发与确认共用 {@code relay-budget-ms}，
 * 预算用尽后停止新派发，只收集已完成的确认。已经进入的同步调用可能超时返回。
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
    private static final String BACKLOG_SQL = """
            SELECT COUNT(*), COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at), CURRENT_TIMESTAMP(3)), 0)
            FROM bid_event_outbox
            """;

    private final JdbcTemplate jdbc;
    private final BidEventPublisher publisher;
    private final BidPulseProperties props;
    private final Clock clock;
    private final Timer dispatchTimer;
    private final Timer ackWaitTimer;

    /** 当前堆积量（每轮刷新），供 {@code bidpulse.outbox.backlog} gauge 读取 */
    private volatile Backlog backlog = new Backlog(0, 0);

    public BidEventOutboxRelayJob(JdbcTemplate jdbc, BidEventPublisher publisher,
                                  BidPulseProperties props, MeterRegistry meterRegistry) {
        this.jdbc = jdbc;
        this.publisher = publisher;
        this.props = props;
        this.clock = meterRegistry.config().clock();
        dispatchTimer = meterRegistry.timer("bidpulse.outbox.relay.dispatch");
        ackWaitTimer = meterRegistry.timer("bidpulse.outbox.relay.ack.wait");
        meterRegistry.gauge("bidpulse.outbox.backlog", this, j -> j.backlog.count());
        meterRegistry.gauge("bidpulse.outbox.oldest.seconds", this, j -> j.backlog.oldestSeconds());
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
            backlog = new Backlog(0, 0);
            return;
        }

        long timeoutMs = props.getOutbox().getSendTimeoutMs();
        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        long start = clock.monotonicTime();
        long deadline = start + TimeUnit.MILLISECONDS.toNanos(props.getOutbox().getRelayBudgetMs());
        // 1) 同步 send 可能阻塞，返回后要先检查预算再派发下一行。
        List<PendingRow> pending = new ArrayList<>(rows.size());
        for (RelayRow row : rows) {
            if (deadline - clock.monotonicTime() <= 0 || Thread.currentThread().isInterrupted()) {
                break;
            }
            pending.add(new PendingRow(row.id(),
                    publisher.sendAsync(row.partKey(), row.payload(), timeoutMs)));
        }
        long dispatched = clock.monotonicTime();
        dispatchTimer.record(dispatched - start, TimeUnit.NANOSECONDS);

        // 2) 超过预算仍可非阻塞地取回后续行已经完成的确认。
        List<Long> sent = new ArrayList<>(rows.size());
        for (PendingRow p : pending) {
            long remaining = deadline - clock.monotonicTime();
            if (await(p.future(), Math.min(timeoutNanos, remaining))) {
                sent.add(p.id());
            }
        }
        ackWaitTimer.record(clock.monotonicTime() - dispatched, TimeUnit.NANOSECONDS);

        if (sent.size() < rows.size()) {
            log.warn("Outbox 中继本轮已确认 {} 行，未确认 {} 行，未派发 {} 行",
                    sent.size(), pending.size() - sent.size(), rows.size() - pending.size());
        }

        // 3) 只删除已经拿到 broker 确认的行
        if (!sent.isEmpty()) {
            jdbc.update(DELETE_SQL + placeholders(sent.size()), sent.toArray());
            log.debug("Outbox 中继本轮发送并清除 {} 行", sent.size());
        }
        backlog = readBacklog();
    }

    private static boolean await(CompletableFuture<Boolean> future, long timeoutNanos) {
        if (future == null) {
            return false;
        }
        try {
            if (timeoutNanos <= 0 || Thread.currentThread().isInterrupted()) {
                return Boolean.TRUE.equals(future.getNow(false));
            }
            return Boolean.TRUE.equals(future.get(timeoutNanos, TimeUnit.NANOSECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private Backlog readBacklog() {
        try {
            Backlog result = jdbc.queryForObject(BACKLOG_SQL,
                    (rs, i) -> new Backlog(rs.getLong(1), Math.max(0, rs.getLong(2))));
            return result == null ? new Backlog(0, 0) : result;
        } catch (Exception e) {
            return new Backlog(-1, -1); // 区分监控读失败与确认无积压
        }
    }

    private record Backlog(long count, long oldestSeconds) {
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
