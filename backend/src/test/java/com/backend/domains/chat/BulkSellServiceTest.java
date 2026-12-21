package com.backend.domains.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.backend.common.exception.ApiException;
import com.backend.common.exception.ErrorCode;
import com.backend.domains.member.domain.MemberAccount;
import com.backend.domains.trade.TradePlanner;
import com.backend.domains.trade.TradePlanner.Plan;
import com.backend.market.Currency;
import com.backend.market.Market;
import com.backend.market.TradingService;
import com.backend.market.dto.MarketDtos.AccountSummary;
import com.backend.market.dto.MarketDtos.Holding;
import com.backend.market.dto.MarketDtos.MarketSummary;

class BulkSellServiceTest {

	private final TradingService trading = mock(TradingService.class);
	private final TradePlanner planner = mock(TradePlanner.class);
	private final MemberAccount account = mock(MemberAccount.class);
	private final BulkSellService service = new BulkSellService(trading, planner);

	private Holding holding(String symbol, Market market, long quantity, long sellable) {
		return new Holding(symbol, symbol, market, market.currency(), quantity, sellable,
			BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0);
	}

	private void summary(List<Holding> domestic, List<Holding> overseas) {
		MarketSummary us = overseas == null ? null : new MarketSummary(Currency.USD,
			BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, overseas);
		when(trading.summary(account)).thenReturn(new AccountSummary(1L, Currency.KRW,
			BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0,
			domestic, us, null, null));
		when(planner.plan(eq(account), anyString(), anyString(), eq("SELL"), anyLong(), isNull(), isNull()))
			.thenAnswer(i -> new Plan(Market.parse(i.getArgument(2)), i.getArgument(1), i.getArgument(1),
				"SELL", i.getArgument(4), null, BigDecimal.TEN, "시장가"));
	}

	@Test
	void preparesMoreThanFiveHoldingsWithoutExecutingOrders() {
		summary(IntStream.range(0, 8).mapToObj(i -> holding("S" + i, Market.KRX, 10, 10)).toList(), List.of());
		var result = service.prepare(account);
		assertThat(result.plans()).hasSize(8).allMatch(p -> p.quantity() == 10 && p.side().equals("SELL"));
		assertThat(result.skipped()).isEmpty();
		verify(planner, never()).execute(any(), any());
	}

	@Test
	void usesSellableQuantityAndIncludesOverseasExchange() {
		summary(List.of(holding("005930", Market.KRX, 10, 4)), List.of(holding("SPY", Market.AMEX, 3, 3)));
		var result = service.prepare(account);
		assertThat(result.plans()).extracting(Plan::quantity).containsExactly(4L, 3L);
		assertThat(result.plans().get(1).market()).isEqualTo(Market.AMEX);
		assertThat(result.skipped()).hasSize(1);
		assertThat(result.overseasUnavailable()).isFalse();
	}

	@Test
	void oneFailureDoesNotDiscardOtherPlansAndUnavailableOverseasIsExplicit() {
		summary(List.of(holding("A", Market.KRX, 1, 1), holding("B", Market.KRX, 2, 2), holding("C", Market.KRX, 1, 0)), null);
		when(planner.plan(account, "A", "KRX", "SELL", 1L, null, null))
			.thenThrow(ApiException.of(ErrorCode.ORDER_INVALID, "시세 조회 실패"));
		var result = service.prepare(account);
		assertThat(result.plans()).extracting(Plan::symbol).containsExactly("B");
		assertThat(result.skipped()).hasSize(2);
		assertThat(result.overseasUnavailable()).isTrue();
	}

	@Test
	void tooManyHoldingsAreRejectedRatherThanSilentlyTruncated() {
		summary(IntStream.range(0, 51).mapToObj(i -> holding("S" + i, Market.KRX, 1, 1)).toList(), List.of());
		assertThatThrownBy(() -> service.prepare(account)).isInstanceOf(ApiException.class);
	}

	@Test
	void normalOrderLimitsStillApply() {
		summary(List.of(holding("A", Market.KRX, 1, 1)), List.of());
		org.mockito.Mockito.doThrow(ApiException.of(ErrorCode.ORDER_LIMIT_EXCEEDED, "한도 초과"))
			.when(planner).enforceLimits(eq(account), any());
		assertThat(service.prepare(account).plans()).isEmpty();
	}
}
