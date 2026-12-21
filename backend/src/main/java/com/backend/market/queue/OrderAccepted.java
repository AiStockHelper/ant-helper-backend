package com.backend.market.queue;

/** 원장의 접수 성공 트랜잭션 안에서 자동매매 장부도 함께 반영하기 위한 내부 이벤트. */
public record OrderAccepted(KisOrderRequest request) {
}
