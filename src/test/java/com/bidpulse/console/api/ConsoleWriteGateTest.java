package com.bidpulse.console.api;

import com.bidpulse.admin.AdAdminService;
import com.bidpulse.api.BizException;
import com.bidpulse.api.dto.AdUpsertRequest;
import com.bidpulse.bid.BidRequest;
import com.bidpulse.bid.BidService;
import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.console.command.ConsoleKafkaCommandService;
import com.bidpulse.console.command.ConsoleOpsCommandService;
import com.bidpulse.console.query.ConsoleBidTraceService;
import com.bidpulse.console.query.ConsoleKafkaQueryService;
import com.bidpulse.console.query.ConsoleOpsQueryService;
import com.bidpulse.console.query.ConsoleOverviewService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 控制台写开关的契约测试：allow-write=false 时，所有写入口必须 403 且没有副作用。
 *
 * <p>控制台已有登录/角色；{@code allow-write} 是额外的全局安全闸：任何一个新写接口漏写
 * {@code requireWrite()} 都会造成“暂停消费/重放 DLT/改预算/改实验开关”在允许写时被直接暴露，
 * 因此这里逐入口锁住。
 */
@ExtendWith(MockitoExtension.class)
class ConsoleWriteGateTest {

    @Mock
    private AdAdminService adAdminService;
    @Mock
    private ConsoleOpsQueryService opsQueryService;
    @Mock
    private ConsoleOpsCommandService opsCommandService;
    @Mock
    private ConsoleKafkaQueryService kafkaQueryService;
    @Mock
    private ConsoleKafkaCommandService kafkaCommandService;
    @Mock
    private BidService bidService;
    @Mock
    private ConsoleOverviewService overviewService;
    @Mock
    private ConsoleBidTraceService bidTraceService;

    private BidPulseProperties props;
    private ConsoleAdsController ads;
    private ConsoleOpsController ops;
    private ConsoleKafkaController kafka;
    private ConsoleExperimentsController experiments;
    private ConsoleBidController bids;

    @BeforeEach
    void setUp() {
        props = new BidPulseProperties();
        props.getConsole().setAllowWrite(false);
        ads = new ConsoleAdsController(adAdminService, props);
        ops = new ConsoleOpsController(opsQueryService, opsCommandService, props);
        kafka = new ConsoleKafkaController(kafkaQueryService, kafkaCommandService, props);
        experiments = new ConsoleExperimentsController(props);
        bids = new ConsoleBidController(bidService, overviewService, bidTraceService, props);
    }

    @Test
    @DisplayName("控制台竞价在写开关关闭时 403 且不触达竞价链路")
    void consoleBidForbidden() {
        assertForbidden(() -> bids.bid(new BidRequest()));
        verifyNoInteractions(bidService);
    }

    @Test
    @DisplayName("广告创建/更新/状态/预算全部 403 且不触达 AdAdminService")
    void adWritesForbidden() {
        assertForbidden(() -> ads.create(new AdUpsertRequest()));
        assertForbidden(() -> ads.update(1L, new AdUpsertRequest()));
        assertForbidden(() -> ads.changeStatus(1L, 1));
        assertForbidden(() -> ads.updateBudget(1L, new BigDecimal("100.00")));
        verifyNoInteractions(adAdminService);
    }

    @Test
    @DisplayName("DLT 重放/对账全部 403 且不触达任务或 Kafka")
    void opsWritesForbidden() {
        assertForbidden(() -> ops.replay(10, null));
        assertForbidden(() -> ops.replayOne(0, 0, null));
        assertForbidden(() -> ops.runRecon(null));
        verifyNoInteractions(opsQueryService, opsCommandService);
    }

    @Test
    @DisplayName("消费组暂停/恢复 403 且不触达查询/命令服务")
    void kafkaWritesForbidden() {
        assertForbidden(() -> kafka.pause(null));
        assertForbidden(() -> kafka.resume(null));
        verifyNoInteractions(kafkaQueryService, kafkaCommandService);
    }

    @Test
    @DisplayName("实验开关写入 403 且配置保持不变")
    void experimentWritesForbidden() {
        assertForbidden(() -> experiments.update(
                new ConsoleExperimentsController.ExperimentsUpdate(false, true, false, 5)));

        assertEquals(true, props.getFallback().isEnabled());
        assertEquals(false, props.getFallback().isForce());
        assertEquals(true, props.getFrequency().isEnabled());
        assertEquals(3, props.getFrequency().getMaxPerHour());
    }

    private static void assertForbidden(Executable action) {
        BizException e = assertThrows(BizException.class, action);
        assertEquals(403, e.getStatus());
    }
}
