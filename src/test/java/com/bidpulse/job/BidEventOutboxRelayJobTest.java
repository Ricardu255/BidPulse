package com.bidpulse.job;

import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.infra.kafka.BidEventPublisher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        publisher = mock(BidEventPublisher.class);
        job = new BidEventOutboxRelayJob(jdbc, publisher, new BidPulseProperties(),
                new SimpleMeterRegistry());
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
    @DisplayName("无待投递行 → 不触碰发送器也不删除")
    void idleWhenNoRows() throws Exception {
        stubRows(new long[0], new String[0], new String[0]);

        job.relay();

        verify(publisher, never()).sendAsync(anyString(), anyString(), anyLong());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
}
