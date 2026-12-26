package com.bidpulse.infra.buffer;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.event.BidEvent;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Outbox 缓冲的语义测试：计费事件「绝不能丢」。
 *
 * <p>与 {@code BidDetailBuffer}（可丢、可采样）最大的差异在这里固化：
 * 队列满时退化为同步 INSERT，序列化毒丸单独跳过而不是整批报废。
 */
class BidEventOutboxBufferTest {

    private JdbcTemplate jdbc;
    private SimpleMeterRegistry meterRegistry;
    private BidPulseProperties props;
    private ObjectMapper mapper;

    /** 轮询等待条件成立（骨架依赖真实线程时序，固定 sleep 脆且慢） */
    private static void waitFor(java.util.function.Supplier<Boolean> condition) {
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

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        meterRegistry = new SimpleMeterRegistry();
        mapper = new ObjectMapper();
        props = new BidPulseProperties();
    }

    private BidEvent event(String eventId) {
        return BidEvent.builder()
                .eventId(eventId)
                .requestId("req-" + eventId)
                .ts(1_700_000_000_000L)
                .region("CN-310000")
                .adId(1001L)
                .advertiserId(10)
                .hasAd(true)
                .build();
    }

    @Test
    @DisplayName("入队事件被攒批写入 bid_event_outbox，载荷 JSON 与分区键正确")
    void enqueuedEventsAreFlushedToOutboxTable() {
        BidEventOutboxBuffer buffer = new BidEventOutboxBuffer(jdbc, mapper, meterRegistry, props);
        buffer.afterPropertiesSet();

        buffer.enqueue(event("evt-1"));
        buffer.enqueue(event("evt-2"));

        waitFor(() -> buffer.flushedTotal() == 2);

        ArgumentCaptor<List<Object[]>> captor = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(anyString(), captor.capture());
        List<Object[]> rows = captor.getValue();
        assertEquals(2, rows.size());
        assertEquals("evt-1", rows.get(0)[0]);
        assertEquals("1001", rows.get(0)[1]); // partKey = adId
        assertTrue(((String) rows.get(0)[2]).contains("\"evt-1\"")); // payload 是 JSON 文本
        buffer.destroy();
    }

    @Test
    @DisplayName("队列满时同步兜底 INSERT（丢账不可接受，慢一拍可以），且后台批次正常刷出")
    void fallsBackToSyncInsertWhenQueueFull() throws Exception {
        // 队列容量压到最小合法值 100，batchSize=10，linger 10ms，让测试快速且可断言
        BidPulseProperties small = new BidPulseProperties();
        small.getOutbox().setQueueCap(100);
        small.getOutbox().setBatchSize(10);
        small.getOutbox().setFlushMs(10);
        BidEventOutboxBuffer buffer = new BidEventOutboxBuffer(jdbc, mapper, meterRegistry, small);

        CountDownLatch flushEntered = new CountDownLatch(1);
        CountDownLatch releaseFlush = new CountDownLatch(1);
        when(jdbc.batchUpdate(anyString(), anyList())).thenAnswer(inv -> {
            flushEntered.countDown();
            assertTrue(releaseFlush.await(5, TimeUnit.SECONDS), "测试应在超时前释放刷盘");
            List<?> rows = inv.getArgument(1);
            // batchUpdate 正确返回 int[]；返回 Integer 会在运行期抛 ClassCastException 被后台吞掉
            return new int[rows.size()];
        });
        buffer.afterPropertiesSet();

        // 第一条进入后台批次并阻塞在 batchUpdate 上，确保后续入队不会先被提前抽走
        buffer.enqueue(event("evt-first"));
        assertTrue(flushEntered.await(3, TimeUnit.SECONDS), "后台线程应在 linger 后进入刷盘");

        // 队列容量 100：前 100 条入队，之后 3 条走同步兜底 INSERT
        for (int i = 0; i < 103; i++) {
            buffer.enqueue(event("evt-" + i));
        }

        assertEquals(3.0, meterRegistry.counter(BidEventOutboxBuffer.SYNC_FALLBACK_METRIC).count(),
                "队列满后的 3 条应走同步兜底");
        verify(jdbc, times(3)).update(anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        releaseFlush.countDown();
        // 第一条 + 队列中 100 条最终都应被后台批次成功刷出（共 101 条）
        waitFor(() -> buffer.flushedTotal() == 101);
        buffer.destroy();
    }

    @Test
    @DisplayName("flush 落库瞬时失败不抛异常也不丢批：保留批次重试直到成功")
    void flushFailureRetriesWithoutLosingBatch() {
        BidPulseProperties small = new BidPulseProperties();
        small.getOutbox().setBatchSize(10);
        small.getOutbox().setFlushMs(10);
        BidEventOutboxBuffer buffer = new BidEventOutboxBuffer(jdbc, mapper, meterRegistry, small);

        AtomicInteger attempts = new AtomicInteger();
        when(jdbc.batchUpdate(anyString(), anyList())).thenAnswer(inv -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("db down");
            }
            List<?> rows = inv.getArgument(1);
            return new int[rows.size()];
        });
        buffer.afterPropertiesSet();

        buffer.enqueue(event("evt-retry"));

        waitFor(() -> buffer.flushedTotal() == 1);
        assertEquals(2, attempts.get(), "第一次失败后应保留批次重试并成功");
        assertEquals(1.0, meterRegistry.counter(BidEventOutboxBuffer.FLUSH_FAILURES_METRIC).count());
        buffer.destroy();
    }

    @Test
    @DisplayName("序列化毒丸单独跳过，不拖累整批其余事件")
    void poisonEntrySkippedWithoutLosingBatch() throws Exception {
        ObjectMapper failing = mock(ObjectMapper.class);
        BidEventOutboxBuffer buffer = new BidEventOutboxBuffer(jdbc, failing, meterRegistry, props);
        buffer.afterPropertiesSet();

        BidEvent poison = event("evt-poison");
        BidEvent good = event("evt-good");
        // 只有 evt-poison 序列化失败；其余事件走真实序列化
        when(failing.writeValueAsString(poison)).thenThrow(new IllegalStateException("boom"));
        when(failing.writeValueAsString(good)).thenAnswer(inv -> mapper.writeValueAsString(inv.getArgument(0)));

        buffer.enqueue(poison);
        buffer.enqueue(good);
        waitFor(() -> buffer.flushedTotal() == 2);

        ArgumentCaptor<List<Object[]>> captor = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(anyString(), captor.capture());
        assertEquals(1, captor.getValue().size());
        assertEquals("evt-good", captor.getValue().get(0)[0]);
        assertEquals(1.0, meterRegistry.counter(BidEventOutboxBuffer.SERIALIZE_FAILURES_METRIC).count());
        buffer.destroy();
    }

    @Test
    @DisplayName("隔离损坏文件并保留原文，超过一轮上限仍能重放正常事件")
    void quarantinesInvalidSpillsWithoutStarvingValidEvents(@TempDir Path dir) throws IOException {
        props.getOutbox().setSpillDir(dir.toString());
        var buffer = new BidEventOutboxBuffer(jdbc, mapper, meterRegistry, props);
        for (int i = 0; i < 101; i++) {
            Files.writeString(dir.resolve("bp-outbox-" + i + ".tmp.json"), "{");
        }
        buffer.retrySpilled();
        try (var files = Files.list(dir)) {
            assertEquals(100, files.filter(p -> p.toString().endsWith(".invalid")).count());
        }
        Path valid = dir.resolve("bp-outbox-valid.tmp.json");
        Files.writeString(valid, mapper.writeValueAsString(
                new BidEventOutboxBuffer.SpillRecord("evt-good", "1001", "{}")));
        Files.writeString(dir.resolve("bp-outbox-empty.tmp.json"), "null");
        Files.writeString(dir.resolve("bp-outbox-missing.tmp.json"), "{}");
        Files.write(dir.resolve("bp-outbox-encoding.tmp.json"), new byte[] {(byte) 0xff});
        buffer.retrySpilled();
        buffer.retrySpilled();
        verify(jdbc).update(anyString(), eq("evt-good"), eq("1001"), eq("{}"));
        assertFalse(Files.exists(valid));
        for (int i = 0; i < 101; i++) {
            assertEquals("{", Files.readString(dir.resolve("bp-outbox-" + i + ".tmp.json.invalid")));
        }
        try (var files = Files.list(dir)) {
            assertEquals(104, files.filter(p -> p.toString().endsWith(".invalid")).count());
        }
    }

    @Test
    @DisplayName("隔离目标已存在时不覆盖，读失败保留待重试")
    void failedQuarantineAndReadKeepOriginals(@TempDir Path dir) throws IOException {
        props.getOutbox().setSpillDir(dir.toString());
        var buffer = new BidEventOutboxBuffer(jdbc, mapper, meterRegistry, props);
        Path file = Files.writeString(dir.resolve("bp-outbox-x.tmp.json"), "{");
        Path saved = Files.writeString(dir.resolve("bp-outbox-x.tmp.json.invalid"), "saved");
        Path unreadable = Files.createDirectory(dir.resolve("bp-outbox-dir.tmp.json"));
        buffer.retrySpilled();
        assertEquals("{", Files.readString(file));
        assertEquals("saved", Files.readString(saved));
        assertTrue(Files.isDirectory(unreadable));
        verifyNoInteractions(jdbc);
    }

    @Test
    @DisplayName("队列满且同步写库失败时落盘，DB 恢复后新实例重放并删除文件")
    void queueFullSyncFailureSpillsAndReplaysFromNewInstance(@TempDir Path tempDir) throws Exception {
        Path spillDir = tempDir.resolve("outbox");
        BidPulseProperties small = new BidPulseProperties();
        small.getOutbox().setQueueCap(100);
        small.getOutbox().setBatchSize(10);
        small.getOutbox().setFlushMs(10);
        small.getOutbox().setSpillDir(spillDir.toString());
        BidEventOutboxBuffer buffer = new BidEventOutboxBuffer(jdbc, mapper, meterRegistry, small);

        CountDownLatch flushEntered = new CountDownLatch(1);
        CountDownLatch releaseFlush = new CountDownLatch(1);
        when(jdbc.batchUpdate(anyString(), anyList())).thenAnswer(inv -> {
            flushEntered.countDown();
            assertTrue(releaseFlush.await(5, TimeUnit.SECONDS), "测试应在超时前释放刷盘");
            List<?> rows = inv.getArgument(1);
            return new int[rows.size()];
        });
        when(jdbc.update(anyString(), any(), any(), any()))
                .thenThrow(new IllegalStateException("db down"));
        buffer.afterPropertiesSet();
        try {
            assertFalse(Files.exists(spillDir), "启动时不应创建落盘目录");

            buffer.enqueue(event("evt-first"));
            assertTrue(flushEntered.await(3, TimeUnit.SECONDS), "后台线程应阻塞在刷盘");
            for (int i = 0; i < 103; i++) {
                buffer.enqueue(event("evt-" + i));
            }

            assertEquals(3.0, meterRegistry.counter(BidEventOutboxBuffer.SYNC_FALLBACK_METRIC).count());
            assertEquals(3.0, meterRegistry.counter(BidEventOutboxBuffer.SYNC_INSERT_FAILURES_METRIC).count());
            assertEquals(0.0, meterRegistry.counter(BidEventOutboxBuffer.SPILL_FAILURES_METRIC).count());
            List<Path> spilled;
            try (Stream<Path> files = Files.list(spillDir)) {
                spilled = files.filter(p -> p.getFileName().toString().endsWith(".json")).toList();
            }
            assertEquals(3, spilled.size());
            assertTrue(spilled.stream().noneMatch(p -> p.getFileName().toString().contains("evt-")));

            buffer.retrySpilled(); // DB 仍不可用，文件应保留
        } finally {
            releaseFlush.countDown();
            buffer.destroy();
        }

        Path unrelated = Files.writeString(spillDir.resolve("other.json"), "{}");
        JdbcTemplate recoveredJdbc = mock(JdbcTemplate.class);
        BidEventOutboxBuffer recovered = new BidEventOutboxBuffer(recoveredJdbc, mapper, meterRegistry, small);
        recovered.retrySpilled();

        ArgumentCaptor<Object> idCaptor = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Object> partCaptor = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
        verify(recoveredJdbc, times(3)).update(anyString(),
                idCaptor.capture(), partCaptor.capture(), payloadCaptor.capture());
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            String id = (String) idCaptor.getAllValues().get(i);
            ids.add(id);
            assertEquals("1001", partCaptor.getAllValues().get(i));
            assertEquals(mapper.writeValueAsString(event(id)), payloadCaptor.getAllValues().get(i));
        }
        assertEquals(Set.of("evt-100", "evt-101", "evt-102"), ids);
        try (Stream<Path> files = Files.list(spillDir)) {
            assertEquals(List.of(unrelated), files.toList(), "成功重放后只删除本组件的落盘文件");
        }
    }
}
