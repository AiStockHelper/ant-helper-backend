package com.backend.domains.agent;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.backend.domains.member.domain.MemberAccount;
import com.backend.domains.trade.TradePlanner.Plan;
import com.backend.market.Market;
import com.backend.market.queue.*;

class AgentRetryAccountingTest {
	@Test
	void retrySuccessIsRecordedOnceInTheAgentLedger() {
		AgentTaskRepository tasks = mock(AgentTaskRepository.class);
		AgentTradingService trading = mock(AgentTradingService.class);
		AgentPositionRepository positions = mock(AgentPositionRepository.class);
		AgentTradeRepository trades = mock(AgentTradeRepository.class);
		AgentRetryAccounting accounting = new AgentRetryAccounting(tasks, trading, positions, trades);
		AgentTask task = mock(AgentTask.class);
		when(task.getId()).thenReturn(4L);
		when(tasks.findById(4L)).thenReturn(Optional.of(task));
		when(trading.limitsOf(task)).thenReturn(new Limits(BigDecimal.valueOf(10000), "KRW", 100.0, BigDecimal.valueOf(10000), 25.0));
		when(trading.ledgerOf(task)).thenReturn(4L);
		MemberAccount account = mock(MemberAccount.class);
		KisOrderRequest row = KisOrderRequest.create(account, new Plan(Market.KRX, "005930", "삼성전자", "BUY", 2,
			null, BigDecimal.TEN, "시장가"), OrderSource.agent(4L, 8L, "추세 매수"));
		row.beginAttempt();
		row.markSuccess("77");
		when(positions.findFirstByLedgerIdAndMarketAndSymbolAndStatus(any(), any(), any(), any())).thenReturn(Optional.empty());
		when(trades.existsByTaskIdAndOrderNo(4L, "77")).thenReturn(false, true);
		accounting.accepted(new OrderAccepted(row));
		accounting.accepted(new OrderAccepted(row));
		verify(positions, times(1)).save(any());
		verify(trades, times(1)).save(any());
	}

	@Test
	void verificationFailuresAreBoundedAndRequireManualReview() {
		KisOrderRequest row = KisOrderRequest.create(mock(MemberAccount.class),
			new Plan(Market.KRX, "005930", "삼성전자", "BUY", 1, null, BigDecimal.TEN, "시장가"), OrderSource.manual());
		for (int i = 0; i < 10; i++) row.noteVerificationFailure();
		assertThat(row.getManualReviewRequired()).isTrue();
	}
}
