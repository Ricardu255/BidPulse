package com.bidpulse.job;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.infra.kafka.BidEventPublisher;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Outbox 中继任务的语义测试。
 *
 * <p>契约：整批并发派发发送，只有 broker 确认的行才允许删除（至少一次投递）；
 * 未确认的行原样保留到下一轮重试。
 */
class BidEventOutboxRelayJobTest {

    private static final String SELECT_SQL =
            "SELECT id, part_key, payload FROM bid_event_outbox ORDER BY id LIMIT ?";

    private JdbcTemplate jdbc;
    private BidEventPublisher publisher;
    private BidEventOutboxRelayJob job;
    private final MockClock clock = new MockClock();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        publisher = mock(BidEventPublisher.class);
        job = new BidEventOutboxRelayJob(jdbc, publisher, new BidPulseProperties(), metrics);
    }

    /**
     * 桩 {@code jdbc.query(SELECT_SQL, mapper, limit)}：
     * 用模拟的 ResultSet 驱动真实 RowMapper（中继自己的 lambda），
     * 行数据按 [id, partKey, payload] 给出。
     */
    private void stubRows(long[] ids, String[] partKeys, String[] payloads) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(meta.getColumnCount()).thenReturn(3);
        when(rs.getMetaData()).thenReturn(meta);

        // 游标式模拟：next() 先推进，列读取返回游标所在行（与真实 JdbcTemplate 行为对齐）
        int[] cursor = {0};
        when(rs.next()).thenAnswer(inv -> {
            if (cursor[0] < ids.length) {
                cursor[0]++;
                return true;
            }
            return false;
        });
        when(rs.getLong(1)).thenAnswer(inv -> ids[cursor[0] - 1]);
        when(rs.getString(2)).thenAnswer(inv -> partKeys[cursor[0] - 1]);
        when(rs.getString(3)).thenAnswer(inv -> payloads[cursor[0] - 1]);

        when(jdbc.query(eq(SELECT_SQL), any(RowMapper.class), anyInt()))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    List<Object> out = new ArrayList<>();
                    // 与真实 JdbcTemplate 相同的顺序：先 next() 再 mapRow，行号从 0 起
                    while (rs.next()) {
                        out.add(mapper.mapRow(rs, cursor[0] - 1));
                    }
                    return out;
                });
    }

    @Test
    @DisplayName("派发耗尽整批预算 → 停止发新行，保留未确认行，仍删除已确认行")
    void slowDispatchStopsAtBudgetAndKeepsUnconfirmedAndUnsentRows() throws Exception {
        stubRows(new long[]{1, 2, 3}, new String[]{"a", "b", "c"}, new String[]{"A", "B", "C"});
        CompletableFuture<Boolean> pending = mock(CompletableFuture.class);
        when(publisher.sendAsync("a", "A", 3000L)).thenReturn(pending);
        when(publisher.sendAsync("b", "B", 3000L)).thenAnswer(inv -> {
            clock.add(Duration.ofSeconds(5));
            return CompletableFuture.completedFuture(true);
        });

        job.relay();

        verify(publisher, never()).sendAsync(eq("c"), anyString(), anyLong());
        verify(pending, never()).get(anyLong(), any(TimeUnit.class));
        ArgumentCaptor<Object[]> deleted = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), deleted.capture());
        assertArrayEquals(new Object[]{2L}, deleted.getValue());
        assertEquals(5.0, metrics.get("bidpulse.outbox.relay.dispatch").timer().totalTime(TimeUnit.SECONDS));
        assertEquals(0.0, metrics.get("bidpulse.outbox.relay.ack.wait").timer().totalTime(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("确认阶段共享剩余预算，不能为下一行重新计时")
    void waitsOnlyForRemainingBatchTime() throws Exception {
        stubRows(new long[]{1, 2}, new String[]{"a", "b"}, new String[]{"A", "B"});
        CompletableFuture<Boolean> first = mock(CompletableFuture.class);
        CompletableFuture<Boolean> second = mock(CompletableFuture.class);
        when(publisher.sendAsync("a", "A", 3000L)).thenReturn(first);
        when(publisher.sendAsync("b", "B", 3000L)).thenAnswer(inv -> {
            clock.add(Duration.ofSeconds(4));
            return second;
        });
        when(first.get(anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
            clock.add(Duration.ofSeconds(1));
            throw new java.util.concurrent.TimeoutException();
        });

        job.relay();

        verify(first).get(TimeUnit.SECONDS.toNanos(1), TimeUnit.NANOSECONDS);
        verify(second, never()).get(anyLong(), any(TimeUnit.class));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
        assertEquals(1.0, metrics.get("bidpulse.outbox.relay.ack.wait").timer().totalTime(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("单次同步派发超出配置预算 → 未派发的行可在下一轮正常发送")
    void resetsConfiguredBudgetForNextBatch() throws Exception {
        BidPulseProperties props = new BidPulseProperties();
        props.getOutbox().setRelayBudgetMs(200);
        SimpleMeterRegistry registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
        job = new BidEventOutboxRelayJob(jdbc, publisher, props, registry);
        stubRows(new long[]{1, 2}, new String[]{"a", "b"}, new String[]{"A", "B"});
        when(publisher.sendAsync("a", "A", 3000L)).thenAnswer(inv -> {
            clock.add(Duration.ofMillis(250));
            return CompletableFuture.completedFuture(true);
        });
        when(publisher.sendAsync("b", "B", 3000L)).thenReturn(CompletableFuture.completedFuture(true));
        job.relay();
        verify(publisher, never()).sendAsync(eq("b"), anyString(), anyLong());

        stubRows(new long[]{2}, new String[]{"b"}, new String[]{"B"});
        job.relay();
        verify(publisher).sendAsync("b", "B", 3000L);
        ArgumentCaptor<Object[]> deleted = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, times(2)).update(anyString(), deleted.capture());
        assertArrayEquals(new Object[]{1L}, deleted.getAllValues().get(0));
        assertArrayEquals(new Object[]{2L}, deleted.getAllValues().get(1));
    }

    @Test
    @DisplayName("全部发送成功 → 按 id 删除对应行")
    void deletesOnlyConfirmedRows() throws Exception {
        stubRows(new long[]{1, 2}, new String[]{"1001", "1002"},
                new String[]{"{\"eventId\":\"a\"}", "{\"eventId\":\"b\"}"});
        when(publisher.sendAsync(anyString(), anyString(), eq(3000L)))
                .thenReturn(CompletableFuture.completedFuture(true));

        job.relay();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Object[]> captor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), captor.capture());
        assertArrayEquals(new Object[]{1L, 2L}, captor.getValue());
    }

    @Test
    @DisplayName("第一行发送失败 → 不删除任何行（整批已并发派发，失败行留待重试）")
    void stopsAndKeepsRowsWhenFirstSendFails() throws Exception {
        stubRows(new long[]{1, 2}, new String[]{"1001", "1002"},
                new String[]{"{\"a\":1}", "{\"b\":2}"});
        when(publisher.sendAsync(anyString(), anyString(), eq(3000L)))
                .thenReturn(CompletableFuture.completedFuture(false));

        job.relay();

        verify(jdbc, never()).update(anyString(), any(Object[].class));
        // 两行都先异步派发（不再逐条同步等待），但都未确认 → 都不删除
        verify(publisher, times(2)).sendAsync(anyString(), anyString(), anyLong());
    }

    @Test
    @DisplayName("第二行失败 → 只删除已确认的第一行")
    void deletesPartiallyWhenSecondSendFails() throws Exception {
        stubRows(new long[]{1, 2}, new String[]{"1001", "1002"},
                new String[]{"{\"a\":1}", "{\"b\":2}"});
        when(publisher.sendAsync(eq("1001"), anyString(), eq(3000L)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(publisher.sendAsync(eq("1002"), anyString(), eq(3000L)))
                .thenReturn(CompletableFuture.completedFuture(false));

        job.relay();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Object[]> captor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), captor.capture());
        assertArrayEquals(new Object[]{1L}, captor.getValue());
    }

    @Test
    @DisplayName("积压指标读取失败时不把未知值显示为零，下一轮空表恢复为零")
    void unavailableBacklogIsDistinctFromEmptyBacklog() throws Exception {
        stubRows(new long[]{1}, new String[]{"a"}, new String[]{"A"});
        when(jdbc.queryForObject(anyString(), any(RowMapper.class)))
                .thenThrow(new IllegalStateException("unavailable"));
        job.relay();
        assertEquals(-1.0, metrics.get("bidpulse.outbox.backlog").gauge().value());
        assertEquals(-1.0, metrics.get("bidpulse.outbox.oldest.seconds").gauge().value());

        job.relay();
        assertEquals(0.0, metrics.get("bidpulse.outbox.backlog").gauge().value());
        assertEquals(0.0, metrics.get("bidpulse.outbox.oldest.seconds").gauge().value());
    }

    @Test
    @DisplayName("无待投递行 → 不触碰发送器也不删除")
    void idleWhenNoRows() throws Exception {
        stubRows(new long[0], new String[0], new String[0]);

        job.relay();

        verify(publisher, never()).sendAsync(anyString(), anyString(), anyLong());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
}
