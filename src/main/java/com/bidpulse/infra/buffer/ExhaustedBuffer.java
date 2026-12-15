package com.bidpulse.infra.buffer;

import com.bidpulse.infra.persistence.AdMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * M9 · 「广告预算耗尽」状态回写缓冲。
 *
 * <p><b>职责</b>：承接竞价主链路在计费相位结束后投递的「余额不足」广告 id，
 * 由 {@link BatchedFlusher} 攒批后一次性 {@code UPDATE ad SET status = 3 WHERE id IN (...)}，
 * 把 N 次数据库往返压成 1 次。
 *
 * <p><b>为什么不用同步逐条写</b>：{@code status = 3} 只是<b>检索优化</b>，不是正确性依赖——
 * 真正的「能不能扣、扣多少」由 Redis 的 Lua 脚本每次请求实时判定，本状态的作用仅仅是让
 * 后续检索的 {@code WHERE a.status = 1} 少返回一条。既然丢了也没有业务后果，就不该为它
 * 阻塞请求线程（RTB 的出价响应窗口是百毫秒级）、也不该为它反复消耗 Hikari 连接与 fsync。
 *
 * <p><b>为什么攒批而不是「每请求开线程立即写」</b>：延迟 {@code FLUSH_MS}（50ms）的代价是
 * 「这 50ms 内同一广告会被多查一次、多跑一次 Lua 并再次返回余额不足」，即多一次 Redis
 * 往返（亚毫秒级），业务后果为零；而逐条 UPDATE 的成本是每次一个网络往返 + 一次 redo fsync
 * + 一次连接借还，是真实的数据库压力。用一个几乎无代价的延迟换掉 N 倍写入压力，是划算的。
 *
 * <p><b>队列满的处理</b>：队列有界（{@code QUEUE_CAP}），满时直接丢弃，<b>绝不阻塞、绝不抛异常</b>。
 * 丢弃的后果仅是「该广告下次请求时还会被查到、再判一次余额不足」，可自愈。
 *
 * <p><b>与 {@link BidDetailBuffer} 的分工</b>：两者都套同一个 {@link BatchedFlusher} 骨架，
 * 参数不同——本类攒批窗口更短（50ms vs 200ms）、批次更小（100 vs 500），且批内按 adId 去重
 * （同一批 IN 列表出现重复 id 浪费 SQL 长度）；因为状态回写虽不要求实时，
 * 但希望尽快生效以早日减少无效检索。
 */
@Slf4j
@Component
public class ExhaustedBuffer implements InitializingBean, DisposableBean {

    /** 队列容量：有界，防止流量尖峰把内存打爆 */
    private static final int QUEUE_CAP = 10_000;
    /** 攒够这么多条就触发一次批量 UPDATE */
    private static final int BATCH_SIZE = 100;
    /** 或最多等这么久（毫秒）也触发一次，保证低流量时单条也能在 50ms 内落库 */
    private static final long FLUSH_MS = 50;

    private final AdMapper adMapper;

    private final BatchedFlusher<Long> flusher;

    /** 因队列满被丢弃的 id 计数之外，骨架还统计入队即丢的量；本计数只记「真正由 1 翻 3」的行数 */
    private final AtomicLong flipped = new AtomicLong(0);

    public ExhaustedBuffer(AdMapper adMapper) {
        this.adMapper = adMapper;
        // dedupWithinBatch=true：同一批内重复的 adId 自动去重（多请求可能命中同一广告），
        // 避免 IN 列表里出现重复 id 浪费 SQL 长度，同时保持插入顺序便于排查
        this.flusher = new BatchedFlusher<>("ad-exhausted-flusher", QUEUE_CAP, BATCH_SIZE, FLUSH_MS,
                true, this::flush);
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
     * 主链路调用：入队一个「余额不足」的广告 id。队列满则丢弃，恒不阻塞主链路。
     *
     * <p><b>调用约束</b>：只允许投递「Redis 正常返回余额不足」的 id。
     * Redis 超时/连接异常（基础设施故障）时<b>绝不能</b>投递——否则 Redis 抖动一次
     * 就会把大批正常广告永久标成耗尽。
     */
    public void enqueue(Long adId) {
        flusher.enqueue(adId);
    }

    /** 暴露给 Actuator / 脚本观测的计数 */
    public long droppedTotal() {
        return flusher.droppedTotal();
    }

    /** 「真正由 status=1 翻成 3」的行数：已是 3（或已删除、已下架）的 id 不计入 */
    public long flushedTotal() {
        return flipped.get();
    }

    /** 批量回写动作：返回值是实际翻转的行数；失败抛给骨架（记日志 + 丢本批，天然自愈） */
    private void flush(List<Long> batch) {
        int rows = adMapper.markExhaustedBatch(new ArrayList<>(batch));
        flipped.addAndGet(rows);
    }
}
