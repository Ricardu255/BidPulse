package com.bidpulse.infra.buffer;

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 本地批量刷盘骨架（Design B：攒批上限 + 停留预算 linger）。
 *
 * <p><b>为什么抽这个骨架</b>：{@link BidDetailBuffer} 与 {@link ExhaustedBuffer} 的
 * 后台循环原来逐行重复（poll 第一条 → drainTo → linger 窗口 → flush → 中断收尾），
 * 差异只有队列参数、批内去重与 flush 动作本身。「ack 放在事务提交前」那类问题的教训
 * 同样适用于这里：同一段循环逻辑抄两遍，修一处漏一处的风险是真实的。
 * 骨架把循环固定下来，调用方只声明参数、落库动作与失败策略。
 *
 * <p><b>循环语义</b>：
 * <ol>
 *   <li>空闲等待第一条：最多 {@code flushMs} 没数据则刷掉残留并继续等；</li>
 *   <li>突发流量下 {@code drainTo} 直接凑满一批，立即 flush；</li>
 *   <li>没满则进入 linger 窗口：以 {@code flushMs} 为「自第一条起算」的总停留预算
 *       （而非每条续期，否则低流量下永远刷不出去），预算耗尽带着当前批走；</li>
 *   <li>flush 抛异常：按 {@link FailurePolicy} 处理——可丢数据（明细、状态回写）丢本批并继续；
 *       不可丢数据（Outbox）保留本批、指数退避重试，绝不因瞬时 DB 抖动丢账；</li>
 *   <li>destroy：置停止位 + 中断，退出前把队列残余分批刷完。</li>
 * </ol>
 *
 * <p><b>线程模型</b>：每实例一条常驻 daemon 线程；{@code enqueue()} 只做一次
 * {@code offer()}（µs 级），队列满直接丢弃并计数。需要「队列满不丢」的调用方使用
 * {@link #tryEnqueue(Object)} 并在调用侧退化处理（见 Outbox 的同步兜底）。
 *
 * @param <T> 队列元素类型
 */
@Slf4j
final class BatchedFlusher<T> {

    /** 批量落库失败时的处理策略。 */
    enum FailurePolicy {
        /** 可丢数据：记日志、丢弃本批，继续处理后续数据。 */
        DROP_BATCH,
        /** 不可丢数据：保留本批并退避重试，成功前不丢弃、不推进到下一批。 */
        RETRY_BATCH
    }

    /** 重试退避策略（毫秒）：指数增长，上限封顶。 */
    record RetryPolicy(long initialMs, long maxMs) {
        static final RetryPolicy DEFAULT = new RetryPolicy(100, 1000);

        RetryPolicy {
            if (initialMs <= 0 || maxMs < initialMs) {
                throw new IllegalArgumentException("非法重试退避参数: initial=" + initialMs + ", max=" + maxMs);
            }
        }
    }

    private final String name;
    private final int queueCap;
    private final int batchSize;
    private final long flushMs;
    /** true 时批内按出现顺序去重（ExhaustedBuffer 的 IN 列表不允许重复 id） */
    private final boolean dedupWithinBatch;
    /** 批量落库动作；抛异常视为「本批失败」，处理方式见 failurePolicy */
    private final Consumer<List<T>> flushAction;
    private final FailurePolicy failurePolicy;
    private final RetryPolicy retryPolicy;

    private final ArrayBlockingQueue<T> queue;
    private final Thread flusher;

    private volatile boolean running = true;
    private final AtomicLong dropped = new AtomicLong(0);
    private final AtomicLong flushed = new AtomicLong(0);

    /** 当前攒的批：去重模式用 LinkedHashSet，否则用 ArrayList。仅刷盘线程访问（shutdown 除外，只碰 queue） */
    private Set<T> setBatch;
    private List<T> listBatch;

    BatchedFlusher(String name, int queueCap, int batchSize, long flushMs,
                   boolean dedupWithinBatch, Consumer<List<T>> flushAction) {
        this(name, queueCap, batchSize, flushMs, dedupWithinBatch, flushAction, FailurePolicy.DROP_BATCH);
    }

    BatchedFlusher(String name, int queueCap, int batchSize, long flushMs,
                   boolean dedupWithinBatch, Consumer<List<T>> flushAction, FailurePolicy failurePolicy) {
        this(name, queueCap, batchSize, flushMs, dedupWithinBatch, flushAction, failurePolicy,
                RetryPolicy.DEFAULT);
    }

    BatchedFlusher(String name, int queueCap, int batchSize, long flushMs,
                   boolean dedupWithinBatch, Consumer<List<T>> flushAction, FailurePolicy failurePolicy,
                   RetryPolicy retryPolicy) {
        this.name = name;
        this.queueCap = queueCap;
        this.batchSize = batchSize;
        this.flushMs = flushMs;
        this.dedupWithinBatch = dedupWithinBatch;
        this.flushAction = flushAction;
        this.failurePolicy = failurePolicy;
        this.retryPolicy = retryPolicy;
        this.queue = new ArrayBlockingQueue<>(queueCap);
        this.flusher = new Thread(this::loop, name);
        this.flusher.setDaemon(true);
    }

    void start() {
        flusher.start();
    }

    /**
     * 主链路调用：入队一条。队列满则丢弃（可采样），恒不阻塞、恒不抛异常。
     */
    void enqueue(T item) {
        if (!tryEnqueue(item)) {
            long d = dropped.incrementAndGet();
            if (d % 1000 == 1) {
                log.warn("{} 队列已满(容量{})，丢弃可采样数据，累计 dropped={}", name, queueCap, d);
            }
        }
    }

    /**
     * 非丢弃语义的入队：返回 false 表示队列满、元素未被接受。
     * 供「绝不能丢」的数据（Outbox）在调用侧退化成同步兜底，而不是丢弃。
     */
    boolean tryEnqueue(T item) {
        return queue.offer(item);
    }

    /** 暴露给 Actuator / 控制台观测的计数 */
    public long droppedTotal() {
        return dropped.get();
    }

    public long flushedTotal() {
        return flushed.get();
    }

    /** destroy：置停止位 + 中断，退出前尽力把残余刷完（分批，避免一次过长） */
    void shutdown() {
        running = false;
        flusher.interrupt();
        while (!queue.isEmpty()) {
            drainUpTo(batchSize);
        }
    }

    private void loop() {
        // 去重模式用 LinkedHashSet（同一批内重复元素自动合并、保持插入顺序）；
        // 非去重模式用 ArrayList 复用容器，避免每轮 new。
        setBatch = dedupWithinBatch ? new LinkedHashSet<>(batchSize) : null;
        listBatch = dedupWithinBatch ? null : new ArrayList<>(batchSize);

        while (running) {
            try {
                T first = queue.poll(flushMs, TimeUnit.MILLISECONDS);
                if (first == null) {
                    flushPending(setBatch, listBatch);      // 空闲心跳：刷掉异常残留（正常为空）
                    continue;
                }
                add(setBatch, listBatch, first);            // 第一条入批，攒批窗口启动

                // 突发流量下把立即可用的直接捞过来凑满一批
                drainInto(setBatch, listBatch);
                if (batchSize() >= batchSize) {
                    flushBatch();
                    continue;
                }

                // linger：以 flushMs 为「自第一条起算」的总停留预算，预算耗尽带批走
                long deadline = System.nanoTime() + flushMs * 1_000_000L;
                while (batchSize() < batchSize) {
                    long remain = deadline - System.nanoTime();
                    if (remain <= 0) {
                        break;
                    }
                    T next = queue.poll(remain, TimeUnit.NANOSECONDS);
                    if (next == null) {
                        break;
                    }
                    add(setBatch, listBatch, next);
                }
                flushBatch();
            } catch (InterruptedException ie) {
                // shutdown() 调了 interrupt()：重设中断标志，遵守 Java 中断语义，跳出循环收尾
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.error("{} 异常: {}", name, e.getMessage());   // 仅记日志，不退出循环
                clearBatch(setBatch, listBatch);                  // 本批清空，避免坏数据反复刷导致卡死
            }
        }
        // 线程退出：把攒着的与队列里残余的全部刷完，关闭时不丢缓冲尾数据
        flushPending(setBatch, listBatch);
        while (!queue.isEmpty()) {
            drainUpTo(batchSize);
        }
    }

    private int batchSize() {
        return dedupWithinBatch ? setBatch.size() : listBatch.size();
    }

    private void add(Set<T> setBatch, List<T> listBatch, T item) {
        if (dedupWithinBatch) {
            setBatch.add(item);
        } else {
            listBatch.add(item);
        }
    }

    private void drainInto(Set<T> setBatch, List<T> listBatch) {
        if (dedupWithinBatch) {
            queue.drainTo(setBatch, batchSize - setBatch.size());
        } else {
            queue.drainTo(listBatch, batchSize - listBatch.size());
        }
    }

    private void clearBatch(Set<T> setBatch, List<T> listBatch) {
        if (dedupWithinBatch) {
            setBatch.clear();
        } else {
            listBatch.clear();
        }
    }

    /** 把当前批交给 flush 动作；成功累计 flushed，失败按策略丢弃或退避重试 */
    private void flushBatch() {
        if (batchSize() == 0) {
            return;
        }
        // 必须拷贝：动作是异步消费的（落库/观测计数），交给它之后本容器要立刻复用，
        // 传活引用会让动作拿到的批在返回后被 clearBatch 清空。
        List<T> batch = new ArrayList<>(dedupWithinBatch ? setBatch : listBatch);
        int n = batch.size();
        long backoffMs = retryPolicy.initialMs();

        while (true) {
            try {
                flushAction.accept(batch);
                flushed.addAndGet(n);
                clearBatch(setBatch, listBatch);
                return;
            } catch (Exception e) {
                if (failurePolicy == FailurePolicy.DROP_BATCH) {
                    log.error("{} 批量落库失败（丢弃本批 {} 条）: {}", name, n, e.getMessage());
                    clearBatch(setBatch, listBatch);
                    return;
                }
                if (!running) {
                    // 关闭阶段不无限重试，避免 destroy() 被故障数据库挂住；记录明确错误
                    log.error("{} 已停止，放弃重试本批 {} 条: {}", name, n, e.getMessage());
                    clearBatch(setBatch, listBatch);
                    return;
                }
                log.error("{} 批量落库失败，保留本批 {} 条并在 {}ms 后重试: {}",
                        name, n, backoffMs, e.getMessage());
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    if (!running) {
                        log.error("{} 关闭时被中断，放弃重试本批 {} 条", name, n);
                        clearBatch(setBatch, listBatch);
                    }
                    // 仍在运行时由外层循环重新处理当前批（不丢数据）
                    return;
                }
                backoffMs = Math.min(backoffMs * 2, retryPolicy.maxMs());
            }
        }
    }

    private void flushPending(Set<T> setBatch, List<T> listBatch) {
        if (batchSize() > 0) {
            flushBatch();
        }
    }

    private void drainUpTo(int max) {
        List<T> batch = new ArrayList<>(max);
        queue.drainTo(batch, max);
        if (!batch.isEmpty()) {
            try {
                flushAction.accept(batch);
                flushed.addAndGet(batch.size());
            } catch (Exception e) {
                log.error("{} 退出前刷盘失败（丢弃 {} 条）: {}", name, batch.size(), e.getMessage());
            }
        }
    }
}
