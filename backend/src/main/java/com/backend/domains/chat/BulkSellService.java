package com.backend.domains.chat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.backend.common.exception.ApiException;
import com.backend.common.exception.ErrorCode;
import com.backend.domains.member.domain.MemberAccount;
import com.backend.domains.trade.TradePlanner;
import com.backend.domains.trade.TradePlanner.Plan;
import com.backend.market.TradingService;
import com.backend.market.dto.MarketDtos.Holding;

import lombok.RequiredArgsConstructor;

/** 잔고의 매도 가능 수량으로 계획만 만든다. 실제 주문은 기존 확인 카드 승인 경로에서만 실행한다. */
@Service
@RequiredArgsConstructor
public class BulkSellService {

	public record Skipped(String symbol, String reason) {
	}

	public record Preparation(List<Plan> plans, List<Skipped> skipped, boolean overseasUnavailable) {
	}

	private final TradingService trading;
	private final TradePlanner planner;

	public Preparation prepare(MemberAccount account) {
		var summary = trading.summary(account);
		List<Holding> holdings = new ArrayList<>(summary.holdings());
		if (summary.overseas() != null) {
			holdings.addAll(summary.overseas().holdings());
		}
		// 한 응답의 카드 수를 제한하되 일부 종목을 조용히 잘라내지는 않는다.
		if (holdings.size() > 50) {
			throw ApiException.of(ErrorCode.ORDER_INVALID, "보유 종목이 50개를 넘어 한 번에 준비할 수 없습니다. 시장이나 종목을 나눠 요청해 주세요.");
		}
		List<Plan> plans = new ArrayList<>();
		List<Skipped> skipped = new ArrayList<>();
		Set<String> seen = new LinkedHashSet<>();
		for (Holding h : holdings) {
			if (!seen.add(h.market() + ":" + h.productNumber())) {
				continue;
			}
			long quantity = Math.min(h.quantity(), h.sellableQuantity());
			if (quantity <= 0) {
				skipped.add(new Skipped(h.productNumber(), "매도 가능한 수량이 없습니다. 미체결 주문 등을 확인해 주세요."));
				continue;
			}
			try {
				Plan plan = planner.plan(account, h.productNumber(), h.market().name(), "SELL", quantity, null, null);
				planner.enforceLimits(account, plan);
				planner.requireMarketOpen(plan.market());
				plans.add(plan);
				if (quantity < h.quantity()) {
					skipped.add(new Skipped(h.productNumber(), "일부 수량만 매도 가능합니다. 보유 " + h.quantity() + "주 중 " + quantity + "주만 준비했습니다."));
				}
			} catch (ApiException | com.backend.order.kis.kis_client.exception.KisClientException e) {
				skipped.add(new Skipped(h.productNumber(), e.getMessage()));
			}
		}
		return new Preparation(List.copyOf(plans), List.copyOf(skipped), summary.overseas() == null);
	}
}
