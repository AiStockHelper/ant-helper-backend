package com.backend.domains.agent;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.backend.common.exception.ApiException;
import com.backend.common.exception.ErrorCode;
import com.backend.market.queue.KisOrderRequest;
import com.backend.market.queue.OrderAccepted;
import com.backend.market.queue.OrderSource;

import lombok.RequiredArgsConstructor;

/** 재전송 성공도 자동매매 장부에 반영한다. 이벤트는 원장 갱신과 동일 트랜잭션에서 처리한다. */
@Service
@RequiredArgsConstructor
public class AgentRetryAccounting {
	private final AgentTaskRepository tasks;
	private final AgentTradingService trading;
	private final AgentPositionRepository positions;
	private final AgentTradeRepository trades;

	/** 자동매매 작업이 정지되었거나 한도를 넘으면 과거 판단을 재전송하지 않는다. */
	public void validateRetry(KisOrderRequest row) {
		if (row.getSourceType() != OrderSource.Type.AGENT) return;
		AgentTask task = tasks.findById(row.getSourceRef()).orElseThrow(() -> ApiException.of(ErrorCode.ORDER_INVALID, "작업이 삭제됐습니다."));
		if (task.getStatus() != AgentTask.Status.ACTIVE && task.getStatus() != AgentTask.Status.RUNNING) {
			throw ApiException.of(ErrorCode.ORDER_INVALID, "자동매매 작업이 중지돼 재전송하지 않습니다.");
		}
		var view = trading.view(task);
		var plan = row.toPlan();
		if (view.limits() == null) return;
		if ("BUY".equals(row.getSide())) {
			var cost = plan.estimatedAmount();
			var existing = view.open().stream().filter(p -> p.getMarket() == row.getMarket() && p.getSymbol().equals(row.getSymbol()))
				.map(AgentPosition::cost).reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
			if (cost.compareTo(view.available()) > 0 || existing.add(cost).compareTo(view.limits().positionCap()) > 0
				|| view.boughtToday().add(cost).compareTo(view.limits().dailyBuyCap()) > 0
				|| view.totalPnl().add(view.limits().lossLimitAmount()).signum() <= 0) {
				throw ApiException.of(ErrorCode.ORDER_INVALID, "자동매매 한도가 변경되어 재전송하지 않습니다.");
			}
		} else {
			var held = view.open().stream().filter(p -> p.getMarket() == row.getMarket() && p.getSymbol().equals(row.getSymbol())).findFirst();
			if (held.isEmpty() || held.get().getQuantity() < row.getQuantity()) {
				throw ApiException.of(ErrorCode.ORDER_INVALID, "자동매매 장부의 매도 가능 수량이 부족합니다.");
			}
		}
	}

	@EventListener
	public void accepted(OrderAccepted event) {
		KisOrderRequest r = event.request();
		if (r.getSourceType() != OrderSource.Type.AGENT) return;
		AgentTask task = tasks.findById(r.getSourceRef()).orElseThrow();
		if (trading.limitsOf(task) == null) return;
		Long ledger = trading.ledgerOf(task);
		if (trades.existsByTaskIdAndOrderNo(task.getId(), r.getOrderNo())) return;
		var plan = r.toPlan();
		var price = plan.limitPrice() == null ? plan.refPrice() : plan.limitPrice();
		String reason = r.getSourceReason() == null ? "주문 원장 재처리" : r.getSourceReason();
		AgentPosition pos = positions.findFirstByLedgerIdAndMarketAndSymbolAndStatus(ledger, r.getMarket(), r.getSymbol(), AgentPosition.Status.OPEN).orElse(null);
		if ("BUY".equals(r.getSide())) {
			if (pos == null) positions.save(new AgentPosition(ledger, task.getMemberId(), task.getAccountId(), r.getMarket(), r.getSymbol(), r.getName(), r.getQuantity(), price));
			else pos.addBuy(r.getQuantity(), price);
		} else {
			if (pos == null || pos.getQuantity() < r.getQuantity()) throw new IllegalStateException("재처리 성공의 장부 대조가 필요합니다.");
			pos.applySell(r.getQuantity(), price, reason);
		}
		trades.save(new AgentTrade(ledger, task.getId(), task.getMemberId(), r.getSide(), r.getMarket(), r.getSymbol(), r.getName(), r.getQuantity(), price, r.getOrderNo(), reason));
	}

}
