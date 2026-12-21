package com.backend.domains.trade;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

import com.backend.common.exception.ApiException;

class OrderTypeTest {
	@Test
	void marketAndLimitAreValidatedBeforePreparingAnOrder() {
		TradePlanner planner = mock(TradePlanner.class, CALLS_REAL_METHODS);
		doReturn(null).when(planner).plan(null, "SPY", "AMEX", "BUY", 1L, null, null);
		planner.planWithType(null, "SPY", "AMEX", "BUY", 1L, null, null, "MARKET");
		verify(planner).plan(null, "SPY", "AMEX", "BUY", 1L, null, null);
		assertThatThrownBy(() -> planner.planWithType(null, "SPY", "AMEX", "BUY", 1L, null, null, "LIMIT"))
			.isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> planner.planWithType(null, "SPY", "AMEX", "BUY", 1L, null, BigDecimal.TEN, "MARKET"))
			.isInstanceOf(ApiException.class);
	}

	@Test
	void explicitLimitPreservesTheRequestedPrice() {
		TradePlanner planner = mock(TradePlanner.class, CALLS_REAL_METHODS);
		doReturn(null).when(planner).plan(null, "005930", "KRX", "SELL", 1L, null, BigDecimal.TEN);
		planner.planWithType(null, "005930", "KRX", "SELL", 1L, null, BigDecimal.TEN, "LIMIT");
		verify(planner).plan(null, "005930", "KRX", "SELL", 1L, null, BigDecimal.TEN);
	}
}
