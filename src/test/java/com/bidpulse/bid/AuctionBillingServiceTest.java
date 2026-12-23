package com.bidpulse.bid;

import com.bidpulse.api.dto.AdUpsertRequest;
import com.bidpulse.breaker.BreakerAction;
import com.bidpulse.breaker.BreakerGate;
import com.bidpulse.config.BidPulseProperties;
import com.bidpulse.entity.Ad;
import com.bidpulse.infra.buffer.ExhaustedBuffer;
import com.bidpulse.infra.redis.BudgetService;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuctionBillingServiceTest {
    private final BudgetService budgets = mock(BudgetService.class);
    private final AuctionBillingService service = new AuctionBillingService(
            budgets, mock(ExhaustedBuffer.class), new BreakerGate() {
                public <T> T call(BreakerAction<T> action) throws Exception { return action.run(); }
                public String impl() { return "test"; }
            }, new BidPulseProperties());

    @Test
    void minimumBidIsOneCent() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertFalse(validator.validateValue(AdUpsertRequest.class, "bid", new BigDecimal("0.0099")).isEmpty());
            assertTrue(validator.validateValue(AdUpsertRequest.class, "bid", new BigDecimal("0.0100")).isEmpty());
        }
    }

    @Test
    void subCentBidCannotWinOrSetTheSecondPrice() {
        Ad tiny = ad(1L, "0.0099");
        Ad valid = ad(2L, "1.2345");
        assertNull(service.bill("tiny", null, List.of(tiny), Long.MAX_VALUE, null).winner());
        when(budgets.deductResult(2L, BigDecimal.TEN, new BigDecimal("1.23"), (String) null))
                .thenReturn(BudgetService.DeductResult.SUCCESS);
        var result = service.bill("valid", null, List.of(valid, tiny), Long.MAX_VALUE, null);
        assertSame(valid, result.winner());
        assertEquals(new BigDecimal("1.23"), result.payPrice());
        verify(budgets, never()).peekBalances(anyList());
    }

    private static Ad ad(long id, String bid) {
        Ad ad = new Ad();
        ad.setId(id);
        ad.setBid(new BigDecimal(bid));
        ad.setDailyBudget(BigDecimal.TEN);
        return ad;
    }
}
