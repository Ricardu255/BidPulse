package com.bidpulse.admin;

import com.bidpulse.api.BizException;
import com.bidpulse.api.dto.AdUpsertRequest;
import com.bidpulse.entity.Ad;
import com.bidpulse.infra.persistence.AdMapper;
import com.bidpulse.infra.redis.BudgetService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * AdAdminService 的纯单测，重点锁住“只改日预算”不覆盖其他字段。
 */
@ExtendWith(MockitoExtension.class)
class AdAdminServiceTest {

    @Mock
    private AdMapper adMapper;
    @Mock
    private BudgetService budgetService;
    @Mock
    private com.bidpulse.bid.AdCandidateCache candidateCache;

    private AdAdminService service;

    @BeforeEach
    void setUp() {
        service = new AdAdminService(adMapper, budgetService, candidateCache);
    }

    @Test
    @DisplayName("只调日预算：走单列更新，不整行 updateAd，并同步 Redis")
    void updateDailyBudget_updatesOnlyBudgetAndSyncsRedis() {
        Ad ad = ad(1L, new BigDecimal("1000.00"));
        when(adMapper.selectById(1L)).thenReturn(ad);
        when(adMapper.updateDailyBudget(1L, new BigDecimal("200.00"))).thenReturn(1);
        when(adMapper.selectDailyBudgetById(1L)).thenReturn(new BigDecimal("200.00"));

        service.updateDailyBudget(1L, new BigDecimal("200.00"));

        verify(adMapper).updateDailyBudget(1L, new BigDecimal("200.00"));
        verify(adMapper, never()).updateAd(any());
        verify(adMapper).selectDailyBudgetById(1L);
        verify(budgetService).applyDailyBudget(1L, new BigDecimal("200.00"));
        verify(candidateCache).invalidateAll();
    }

    @Test
    @DisplayName("预算相同则不写 DB，但仍重放 Redis 并失效缓存")
    void updateDailyBudget_sameValueRetriesRedisWithoutDbWrite() {
        when(adMapper.selectById(1L)).thenReturn(ad(1L, new BigDecimal("1000.00")));
        when(adMapper.selectDailyBudgetById(1L)).thenReturn(new BigDecimal("1000.00"));

        service.updateDailyBudget(1L, new BigDecimal("1000.00"));

        verify(adMapper, never()).updateDailyBudget(any(), any());
        verify(budgetService).applyDailyBudget(1L, new BigDecimal("1000.00"));
        verify(candidateCache).invalidateAll();
    }

    @Test
    @DisplayName("Redis 同步失败后原值重试：首次 503 且保留失效，重试不写 DB 但重放 Redis")
    void updateDailyBudget_failedThenSameValueRetry() {
        when(adMapper.selectById(1L))
                .thenReturn(ad(1L, new BigDecimal("1000.00")), ad(1L, new BigDecimal("200.00")));
        when(adMapper.updateDailyBudget(1L, new BigDecimal("200.00"))).thenReturn(1);
        when(adMapper.selectDailyBudgetById(1L)).thenReturn(new BigDecimal("200.00"));
        when(budgetService.applyDailyBudget(1L, new BigDecimal("200.00")))
                .thenThrow(new RuntimeException("redis down"))
                .thenReturn(new BigDecimal("200.00"));

        BizException e = assertThrows(BizException.class,
                () -> service.updateDailyBudget(1L, new BigDecimal("200.00")));
        assertEquals(503, e.getStatus());
        assertTrue(e.getMessage().contains("已保存") && e.getMessage().contains("重试"));
        verify(candidateCache).invalidateAll();

        service.updateDailyBudget(1L, new BigDecimal("200.00"));

        verify(adMapper, times(1)).updateDailyBudget(1L, new BigDecimal("200.00"));
        verify(adMapper, times(2)).selectDailyBudgetById(1L);
        verify(budgetService, times(2)).applyDailyBudget(1L, new BigDecimal("200.00"));
        verify(candidateCache, times(2)).invalidateAll();
    }

    @Test
    @DisplayName("PUT 原样重提：日预算相同也重放 Redis 并失效缓存")
    void update_sameBudgetResubmissionStillSyncsRedis() {
        when(adMapper.selectById(1L)).thenReturn(ad(1L, new BigDecimal("200.00")));
        when(adMapper.selectDailyBudgetById(1L)).thenReturn(new BigDecimal("200.00"));
        AdUpsertRequest req = new AdUpsertRequest();
        req.setDailyBudget(new BigDecimal("200.00"));

        service.update(1L, req);

        verify(adMapper).updateAd(any());
        verify(adMapper, never()).deleteTargetsByAdId(anyLong());
        verify(budgetService).applyDailyBudget(1L, new BigDecimal("200.00"));
        verify(candidateCache).invalidateAll();
    }

    @Test
    @DisplayName("afterCommit 回调逆序：同步时串行重读最新已提交预算，绝不写回旧快照")
    void updateDailyBudget_reorderedCommitCallbacksNeverWriteStaleBudget() {
        when(adMapper.selectById(1L))
                .thenReturn(ad(1L, new BigDecimal("1000.00")))
                .thenReturn(ad(1L, new BigDecimal("200.00")));
        when(adMapper.updateDailyBudget(1L, new BigDecimal("200.00"))).thenReturn(1);
        when(adMapper.updateDailyBudget(1L, new BigDecimal("300.00"))).thenReturn(1);
        when(adMapper.selectDailyBudgetById(1L)).thenReturn(new BigDecimal("300.00"));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.updateDailyBudget(1L, new BigDecimal("200.00"));
            var first = TransactionSynchronizationManager.getSynchronizations();
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.initSynchronization();
            service.updateDailyBudget(1L, new BigDecimal("300.00"));
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            first.forEach(TransactionSynchronization::afterCommit);

            verify(adMapper, times(2)).selectDailyBudgetById(1L);
            verify(budgetService, times(2)).applyDailyBudget(1L, new BigDecimal("300.00"));
            verify(budgetService, never()).applyDailyBudget(1L, new BigDecimal("200.00"));
            verify(candidateCache, times(2)).invalidateAll();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("同步时广告已被删除：跳过 Redis 写入并保留缓存失效")
    void updateDailyBudget_skipsRedisWhenAdDeletedBeforeSync() {
        when(adMapper.selectById(1L)).thenReturn(ad(1L, new BigDecimal("1000.00")));
        when(adMapper.updateDailyBudget(1L, new BigDecimal("200.00"))).thenReturn(1);
        when(adMapper.selectDailyBudgetById(1L)).thenReturn(null);

        service.updateDailyBudget(1L, new BigDecimal("200.00"));

        verify(adMapper).selectDailyBudgetById(1L);
        verifyNoInteractions(budgetService);
        verify(candidateCache).invalidateAll();
    }

    @Test
    @DisplayName("广告不存在返回 404")
    void updateDailyBudget_missingAdReturns404() {
        when(adMapper.selectById(9L)).thenReturn(null);

        BizException e = assertThrows(BizException.class,
                () -> service.updateDailyBudget(9L, new BigDecimal("200.00")));
        assertEquals(404, e.getStatus());
    }

    @Test
    @DisplayName("预算低于 1 元返回 400，且不查库")
    void updateDailyBudget_tooLowReturns400() {
        BizException e = assertThrows(BizException.class,
                () -> service.updateDailyBudget(1L, new BigDecimal("0.99")));
        assertEquals(400, e.getStatus());
        verifyNoInteractions(adMapper, budgetService);
    }

    private static Ad ad(Long id, BigDecimal dailyBudget) {
        Ad ad = new Ad();
        ad.setId(id);
        ad.setTitle("ad");
        ad.setDailyBudget(dailyBudget);
        return ad;
    }
}
