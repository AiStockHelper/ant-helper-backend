package com.backend.market.queue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.backend.common.exception.ApiException;
import com.backend.common.properties.AppProperties;
import com.backend.domains.member.domain.MemberAccount;
import com.backend.domains.trade.DailyOrderCap;
import com.backend.domains.trade.TradePlanner.Plan;
import com.backend.market.TradingService;
import com.backend.market.dto.MarketDtos.OrderHistoryItem;
import com.backend.market.dto.MarketDtos.OrderOutcome;
import com.backend.market.dto.MarketDtos.OrderRequest;
import com.backend.order.kis.kis_client.exception.KisClientException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 모든 매수·매도 주문의 입구. 주문을 원장(kis_order_request)에 먼저 적재한 뒤 KIS 호출 줄(KisLane)로 보낸다.
 *
 * <ul>
 *   <li>성공하면 SUCCESS 로 기록한다.</li>
 *   <li>무응답만 RETRY_WAIT 로 두며, 10초 간격으로 최초 포함 최대 10회 전송한다.
 *       재전송 전에는 주문 내역을 확인해 이미 접수된 주문을 다시 보내지 않는다.</li>
 *   <li>오류 응답은 종류와 관계없이 기록하고 즉시 종료한다.</li>
 *   <li>자동 실행 재시도는 작업 상태·한도를 재검사하며, 접수 성공과 장부 기록을 함께 반영한다.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderQueueService {

	private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

	public enum State {
		SUCCESS, RETRY, FAILED
	}

	public record Attempt(State state, OrderOutcome outcome) {
	}

	private final KisOrderRequestRepository requests;
	private final TradingService trading;
	private final DailyOrderCap cap;
	private final AppProperties props;
	private final TransactionTemplate tx;
	private final org.springframework.context.ApplicationEventPublisher events;

	/** 한도 확인 → 원장 적재 → 전송. 호출한 쪽은 결과(성공/대기/실패)를 바로 받는다. */
	public OrderOutcome place(MemberAccount account, Plan plan, OrderSource source) {
		cap.reserve(account, plan);
		KisOrderRequest saved;
		try {
			saved = tx.execute(s -> requests.save(KisOrderRequest.create(account, plan, source)));
		} catch (RuntimeException e) {
			cap.release(account, plan);
			throw e;
		}
		return attempt(saved.getId(), account).outcome();
	}

	/** 원장의 한 건을 KIS 로 보낸다(첫 시도와 재시도 모두). */
	public Attempt attempt(Long requestId, MemberAccount account) {
		KisOrderRequest existing = requests.findById(requestId).orElseThrow();
		if (existing.getStatus() == KisOrderRequest.Status.SUCCESS) {
			return new Attempt(State.SUCCESS, new OrderOutcome(true, "이미 증권사에 접수된 주문입니다.", existing.getOrderNo(),
				existing.getSide(), existing.getSymbol(), existing.getName(), existing.getMarket(), existing.getMarket().currency(),
				existing.getQuantity(), existing.getLimitPrice()));
		}
		if (existing.isFinished() || existing.getAttempts() >= KisLimits.ORDER_MAX_ATTEMPTS) {
			if (!existing.isFinished()) {
				finalFail(requestId, account, existing, existing.getFailureKind(), "총 10회 시도 한도에 도달해 요청을 무효 처리했습니다.");
			}
			return new Attempt(State.FAILED, failedOutcome(existing, "종료된 주문 요청입니다."));
		}
		KisOrderRequest row = tx.execute(s -> {
			KisOrderRequest r = requests.findById(requestId).orElseThrow();
			r.beginAttempt();
			return r;
		});
		OrderRequest req = new OrderRequest(row.getMarket(), row.getSymbol(), row.getSide(), row.getQuantity(), row.getLimitPrice());
		OrderOutcome received = null;
		try {
			OrderOutcome out = trading.sendOrder(account, req);
			received = out;
			if (!out.success()) {
				finalFail(requestId, account, row, KisFailure.REJECTED, out.message());
				return new Attempt(State.FAILED, out);
			}
			if (out.orderNo() == null || out.orderNo().isBlank()) {
				return receivedButUnrecorded(requestId, row, out, "성공 응답에 주문번호가 없어 재전송을 중단했습니다. 증권사 내역을 확인해 주세요.");
			}
			markFoundOrder(requestId, out.orderNo());
			log.info("주문 접수 request={} account={} {} {} x{} orderNo={} attempts={}", requestId, account.getId(), row.getSide(),
				row.getSymbol(), row.getQuantity(), out.orderNo(), row.getAttempts());
			return new Attempt(State.SUCCESS, out);
		} catch (ApiException e) {
			// 요청 자체가 잘못된 경우(수량·가격 규칙 등). 다시 보내도 소용없다.
			finalFail(requestId, account, row, KisFailure.REJECTED, e.getMessage());
			throw e;
		} catch (KisClientException e) {
			return afterFailure(requestId, account, row, e);
		} catch (RuntimeException e) {
			if (received != null) {
				return receivedButUnrecorded(requestId, row, received, "증권사 응답 수신 후 장부 반영 오류로 재전송을 중단했습니다. 증권사 주문 내역을 확인해 주세요.");
			}
			String reason = "주문 처리 오류로 종료했습니다: " + e.getClass().getSimpleName();
			finalFail(requestId, account, row, KisFailure.REJECTED, reason);
			return new Attempt(State.FAILED, failedOutcome(row, reason));
		}
	}

	private Attempt receivedButUnrecorded(Long id, KisOrderRequest row, OrderOutcome response, String reason) {
		tx.executeWithoutResult(s -> requests.findById(id).ifPresent(r -> r.markReviewRequired(response.orderNo(), reason)));
		return new Attempt(State.FAILED, failedOutcome(row, reason));
	}

	private Attempt afterFailure(Long requestId, MemberAccount account, KisOrderRequest row, KisClientException e) {
		KisFailure kind = KisFailure.classify(e);
		String message = friendly(e);
		boolean retryable = kind == KisFailure.NETWORK;
		log.warn("주문 실패 request={} account={} attempts={} kind={} retry={}: {}", requestId, account.getId(), row.getAttempts(),
			kind, retryable, e.getMessage());
		OrderOutcome failed = failedOutcome(row, message);
		if (!retryable) {
			finalFail(requestId, account, row, kind, message);
			return new Attempt(State.FAILED, failed);
		}
		LocalDateTime next = LocalDateTime.now(SEOUL).plusSeconds(KisLimits.backoffSeconds(row.getAttempts()));
		tx.executeWithoutResult(s -> requests.findById(requestId).ifPresent(r -> r.markRetry(next, kind, message)));
		String pendingMessage = "주문 접수 성공 응답이 없습니다(" + message + "). 10초 간격으로 최초 포함 최대 "
			+ KisLimits.ORDER_MAX_ATTEMPTS + "회 시도하며, 진행 상황은 '주문 큐'에서 확인할 수 있습니다.";
		return new Attempt(State.RETRY, failed.asPending(pendingMessage));
	}

	private void finalFail(Long requestId, MemberAccount account, KisOrderRequest row, KisFailure kind, String message) {
		tx.executeWithoutResult(s -> requests.findById(requestId).ifPresent(r -> r.markFailed(kind, message)));
		if (account != null) {
			cap.release(account, row.toPlan());
		}
	}

	private static OrderOutcome failedOutcome(KisOrderRequest row, String message) {
		return new OrderOutcome(false, message, null, row.getSide(), row.getSymbol(), row.getName(), row.getMarket(),
			row.getMarket().currency(), row.getQuantity(), row.getLimitPrice());
	}

	private static String friendly(KisClientException e) {
		String m = e.getMessage() == null ? "" : e.getMessage();
		return switch (KisFailure.classify(e)) {
			case RATE_LIMIT -> "증권사 호출 한도 오류: " + m;
			case TOKEN -> "증권사 인증 오류: " + m;
			case NETWORK -> "증권사 서버 응답을 받지 못했습니다";
			case SERVER -> "증권사 서버 오류 응답: " + m;
			case REJECTED -> m.isBlank() ? "증권사가 주문을 거절했습니다." : m;
		};
	}

	/**
	 * 응답을 받지 못해 접수 여부가 불확실했던 주문을 다시 보내기 전에, 오늘 주문 내역에 같은 주문이 이미 있는지 찾는다.
	 * 찾으면 그 주문번호를 돌려준다. 조회 자체가 실패하면 비어 있는 것으로 보지 않고 예외를 던져 이번 재시도를 미룬다.
	 */
	public Optional<String> findAlreadyPlaced(MemberAccount account, KisOrderRequest row) {
		LocalDate today = LocalDate.now(SEOUL);
		if (row.getCreatedAt().toLocalDate().isBefore(today.minusDays(1))) {
			throw new IllegalStateException("오래된 무응답 주문은 최근 주문 내역만으로 접수 여부를 확인할 수 없습니다.");
		}
		LocalDateTime since = row.getCreatedAt().minusSeconds(5);
		List<OrderHistoryItem> items = trading.orderHistory(account, row.getMarket().overseas(), today.minusDays(1), today, 0, 100)
			.getContent();
		boolean undatedMatch = items.stream().anyMatch(i -> i.orderedAt() == null && i.side() != null
			&& i.side().equalsIgnoreCase(row.getSide()) && row.getSymbol().equalsIgnoreCase(i.productNumber())
			&& i.orderQuantity() == row.getQuantity());
		if (undatedMatch) {
			throw new IllegalStateException("주문 시각이 없는 유사 주문이 있어 재전송을 보류합니다.");
		}
		List<String> candidates = items.stream()
			.filter(i -> i.side() != null && i.side().equalsIgnoreCase(row.getSide()))
			.filter(i -> row.getSymbol().equalsIgnoreCase(i.productNumber()))
			.filter(i -> i.orderQuantity() == row.getQuantity())
			.filter(i -> i.orderedAt() != null && !i.orderedAt().atZoneSameInstant(SEOUL).toLocalDateTime().isBefore(since))
			.map(OrderHistoryItem::orderNo)
			.filter(no -> no != null && !no.isBlank())
			.filter(no -> !requests.existsByAccountIdAndOrderNoAndStatus(account.getId(), no, KisOrderRequest.Status.SUCCESS))
			.distinct().toList();
		if (candidates.size() > 1 || candidates.isEmpty() && items.size() >= 100) {
			throw new IllegalStateException("접수 여부를 유일하게 확인할 수 없어 재전송을 보류합니다.");
		}
		return candidates.stream().findFirst();
	}

	public void markFoundOrder(Long requestId, String orderNo) {
		tx.executeWithoutResult(s -> requests.findById(requestId).ifPresent(r -> {
			if (r.getStatus() != KisOrderRequest.Status.SUCCESS) {
				boolean recovered = r.getAttempts() > 1 || r.getFailureKind() != null && r.getFailureKind().isAmbiguous();
				r.markSuccess(orderNo);
				if (recovered) {
					events.publishEvent(new OrderAccepted(r));
				}
			}
		}));
	}

	public void markCancelledOrMissing(Long requestId, MemberAccount account, KisOrderRequest row, String reason) {
		finalFail(requestId, account, row, KisFailure.REJECTED, reason);
	}
}
