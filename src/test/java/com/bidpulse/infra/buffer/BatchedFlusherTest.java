package com.bidpulse.infra.buffer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批量刷盘骨架的契约测试。
 *
 * <p>覆盖五种关键行为：攒批上限触发、停留预算（linger）触发、批内去重、
 * flush 抛异常不退出循环、队列满丢弃计数。shutdown 排空在 OutboxBuffer 的语义层验证。
 */
class BatchedFlusherTest {

    /** 轮询等待条件成立；骨架循环依赖真实线程时序，固定 sleep 既脆又拖慢 */
    private static void waitFor(Supplier<Boolean> condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (condition.get()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        assertTrue(condition.get(), "等待条件超时");
    }

    @Test
    @DisplayName("凑满 batchSize 立即触发一次 flush")
    void flushesWhenBatchSizeReached() {
        List<List<Integer>> flushed = new CopyOnWriteArrayList<>();
        BatchedFlusher<Integer> flusher = new BatchedFlusher<>("t", 100, 3, 60_000, false, flushed::add);
        flusher.start();

        for (int i = 0; i < 3; i++) {
            flusher.enqueue(i);
        }
        waitFor(() -> !flushed.isEmpty());

        assertEquals(List.of(0, 1, 2), flushed.get(0));
        flusher.shutdown();
    }

    @Test
    @DisplayName("不足一批时按停留预算刷出（linger 窗口）")
    void flushesAfterLingerWindow() {
        List<List<Integer>> flushed = new CopyOnWriteArrayList<>();
        // flushMs=100：单条入队后最多 100ms 必须刷出
        BatchedFlusher<Integer> flusher = new BatchedFlusher<>("t", 100, 100, 100, false, flushed::add);
        flusher.start();

        flusher.enqueue(7);
        waitFor(() -> !flushed.isEmpty());

        assertEquals(List.of(7), flushed.get(0));
        flusher.shutdown();
    }

    @Test
    @DisplayName("dedup 模式下同一批内的重复元素自动去重并保持插入顺序")
    void dedupsWithinBatch() {
        List<List<Long>> flushed = new CopyOnWriteArrayList<>();
        BatchedFlusher<Long> flusher = new BatchedFlusher<>("t", 100, 10, 100, true, flushed::add);
        flusher.start();

        flusher.enqueue(1L);
        flusher.enqueue(2L);
        flusher.enqueue(1L);
        flusher.enqueue(3L);
        waitFor(() -> !flushed.isEmpty());

        assertEquals(List.of(1L, 2L, 3L), flushed.get(0));
        flusher.shutdown();
    }

    @Test
    @DisplayName("flush 抛异常只丢本批，线程继续处理后续数据")
    void survivesFlushFailures() {
        List<List<Integer>> flushed = new CopyOnWriteArrayList<>();
        AtomicReference<Boolean> failNext = new AtomicReference<>(true);
        BatchedFlusher<Integer> flusher = new BatchedFlusher<>("t", 100, 2, 50, false, batch -> {
            if (failNext.getAndSet(false)) {
                throw new IllegalStateException("db down");
            }
            flushed.add(batch);
        });
        flusher.start();

        // 第一批（失败被丢，队列未满所以丢弃计数为 0）
        flusher.enqueue(1);
        flusher.enqueue(2);
        waitFor(() -> !failNext.get()); // flush 已执行过一次（标志位被翻转且抛了异常）
        // 第二批（成功）
        flusher.enqueue(3);
        flusher.enqueue(4);

        waitFor(() -> !flushed.isEmpty());
        assertEquals(List.of(3, 4), flushed.get(0));
        assertEquals(0, flusher.droppedTotal());
        flusher.shutdown();
    }

    @Test
    @DisplayName("RETRY_BATCH：落库瞬时失败保留批次重试，不丢数据")
    void retryPolicyKeepsBatchOnTransientFailure() {
        List<List<Integer>> flushed = new CopyOnWriteArrayList<>();
        AtomicInteger attempts = new AtomicInteger();
        BatchedFlusher<Integer> flusher = new BatchedFlusher<>("t", 100, 2, 20, false, batch -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("db temporary down");
            }
            flushed.add(batch);
        }, BatchedFlusher.FailurePolicy.RETRY_BATCH);
        flusher.start();

        flusher.enqueue(1);
        flusher.enqueue(2);

        waitFor(() -> !flushed.isEmpty());
        assertEquals(List.of(1, 2), flushed.get(0), "失败批次应原样保留并重试成功");
        assertEquals(2, attempts.get(), "第一次失败后应再尝试一次");
        flusher.shutdown();
    }

    @Test
    @DisplayName("队列满时丢弃并计数，绝不阻塞调用方")
    void dropsWhenQueueFull() {
        List<List<Integer>> flushed = new CopyOnWriteArrayList<>();
        CountDownLatch block = new CountDownLatch(1);
        // flushMs=100：首批经 linger 窗口很快进入 flush；flush 阻塞住，让队列填满
        BatchedFlusher<Integer> flusher = new BatchedFlusher<>("t", 10, 5, 100, false,
                batch -> {
                    flushed.add(batch);
                    try {
                        block.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                });
        flusher.start();
        flusher.enqueue(-1); // 触发 flush 并阻塞
        waitFor(() -> !flushed.isEmpty()); // 等刷盘线程真的进入阻塞的 flush，避免 drainTo 提前吞掉队列

        for (int i = 0; i < 20; i++) {
            flusher.enqueue(i); // 容量 10，后面 10 条会被丢
        }
        // 不阻塞即视为通过（offer 语义）；丢弃计数 >= 10
        assertTrue(flusher.droppedTotal() >= 10,
                "期望至少丢 10 条，实际 " + flusher.droppedTotal());

        block.countDown();
        flusher.shutdown();
    }

    @Test
    @DisplayName("shutdown 后队列残余全部刷完")
    void shutdownDrainsRemaining() {
        List<Integer> flushed = new CopyOnWriteArrayList<>();
        BatchedFlusher<Integer> flusher = new BatchedFlusher<>("t", 100, 100, 60_000, false,
                batch -> flushed.addAll(batch));
        flusher.start();
        flusher.enqueue(1);
        flusher.enqueue(2);
        flusher.enqueue(3);
        // 未凑满批且 linger 很长：shutdown 必须把残余刷完
        flusher.shutdown();

        waitFor(() -> flushed.size() == 3);
        assertTrue(flushed.containsAll(List.of(1, 2, 3)));
    }
}
