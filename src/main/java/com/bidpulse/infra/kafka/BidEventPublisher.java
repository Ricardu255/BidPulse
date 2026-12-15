package com.bidpulse.infra.kafka;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 竞价事件 Kafka 发送器（供 Outbox 中继任务调用）。
 *
 * <p><b>定位变化</b>：主链路现在把事件写进 {@code bid_event_outbox} 表
 * （见 {@code BidEventOutboxBuffer}），不再在请求路径上触碰 Kafka；
 * 本类只被中继任务 {@code BidEventOutboxRelayJob} 调用，负责「同步发送并确认」。
 *
 * <p><b>为什么是同步确认</b>：中继的删除动作依赖发送结果——只有 broker 确认后才允许
 * 删除 outbox 行。异步 fire-and-forget 会让「已删除但没送达」成为新的丢账窗口，
 * 这正是 Outbox 模式要消灭的。确认超时/失败只返回 false，行保留到下一轮重试。
 *
 * <p>崩溃窗口语义：发送成功后、删除前进程崩溃 → 该事件重投一次，
 * 由消费端 {@code processed_event} 的 {@code (event_id, grp)} 幂等拦截，绝不重复记账。
 * 分区键 = partKey（adId 或 "fallback"），保证同一广告的事件落同一分区、严格有序。
 */
@Slf4j
@Component
public class BidEventPublisher {

    /** 发送失败计数：行会保留重试，但失败量必须可被监控发现。 */
    static final String PUBLISH_FAILURES_METRIC = "bidpulse.kafka.publish.failures";

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final MeterRegistry meterRegistry;
    private final String topic;

    public BidEventPublisher(KafkaTemplate<String, String> kafkaTemplate,
                             MeterRegistry meterRegistry,
                             @Value("${bidpulse.kafka.topic:bid_event}") String topic) {
        this.kafkaTemplate = kafkaTemplate;
        this.meterRegistry = meterRegistry;
        this.topic = topic;
    }

    /**
     * 同步发送一条事件并在超时内等待 broker 确认。
     *
     * @return true = broker 已确认，中继可以安全删除对应 outbox 行；
     *         false = 超时/异常/中断，行保留到下一轮重试
     */
    public boolean sendSync(String partKey, String payload, long timeoutMs) {
        try {
            kafkaTemplate.send(topic, partKey, payload)
                    .get(timeoutMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (Exception e) {
            recordPublishFailure(partKey, e);
            return false;
        }
    }

    /**
     * 异步发送一条事件：立即返回，不阻塞调用方；超时/失败由返回的 future 以
     * {@code false} 结束（并计入失败指标）。
     *
     * <p>中继任务用它在同一批内并发派发所有 send，再按顺序等待各自确认——
     * 吞吐不再受「单条 RTT × 批次大小」限制；数据库删除仍只针对确认成功的行。
     */
    public CompletableFuture<Boolean> sendAsync(String partKey, String payload, long timeoutMs) {
        try {
            return kafkaTemplate.send(topic, partKey, payload)
                    .handle((result, ex) -> {
                        if (ex != null) {
                            recordPublishFailure(partKey, ex);
                            return false;
                        }
                        return true;
                    })
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        recordPublishFailure(partKey, ex);
                        return false;
                    });
        } catch (Exception e) {
            recordPublishFailure(partKey, e);
            return CompletableFuture.completedFuture(false);
        }
    }

    /** 失败只计数 + 记日志；计数器 > 0 说明 Kafka 链路需要排查。 */
    private void recordPublishFailure(String partKey, Throwable e) {
        meterRegistry.counter(PUBLISH_FAILURES_METRIC).increment();
        log.warn("Outbox 中继发送失败（行保留，下一轮重试）partKey={}: {} - {}",
                partKey, e.getClass().getSimpleName(), e.getMessage());
    }
}
