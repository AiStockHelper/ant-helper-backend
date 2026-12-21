package com.backend.domains.chat.tool;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class BulkSellSessionTest {
	@Test
	void bulkIsOnceOnlyAndCannotBeMixedWithOtherOrders() {
		ChatSession s = new ChatSession(1L, 2L, 3L, null, () -> null);
		assertThat(s.allowBulkSellPreparation()).isTrue();
		assertThat(s.allowBulkSellPreparation()).isFalse();
		assertThat(s.allowOrderCall()).isFalse();
		ChatSession other = new ChatSession(1L, 2L, 3L, null, () -> null);
		assertThat(other.allowOrderCall()).isTrue();
		assertThat(other.allowBulkSellPreparation()).isFalse();
	}

	@Test
	void autonomousTasksCannotPrepareAccountWideSales() {
		ChatSession s = new ChatSession(1L, 2L, 3L, null, () -> null).bindAgent(4L, true, 30, 5);
		assertThat(s.allowBulkSellPreparation()).isFalse();
	}
}
