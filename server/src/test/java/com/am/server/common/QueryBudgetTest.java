package com.am.server.common;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class QueryBudgetTest {

    @AfterEach
    void tearDown() {
        QueryBudget.clear();
    }

    @Test
    void noBudgetHasNoRemainingTime() {
        assertThat(QueryBudget.remainingMillis()).isNull();
    }

    @Test
    void remainingBudgetUsesStartTimeAndFloorsAtOne() {
        QueryBudget.Budget budget = new QueryBudget.Budget(10, 0);
        assertThat(QueryBudget.remainingMillis(budget, 0)).isEqualTo(10L);
        assertThat(QueryBudget.remainingMillis(budget, 7_000_000)).isEqualTo(3);
        assertThat(QueryBudget.remainingMillis(budget, 20_000_000)).isEqualTo(1);
        assertThat(QueryBudget.remainingMillis(budget, 30_000_000)).isEqualTo(1);
    }

    @Test
    void budgetScopeCannotLeakAcrossRequests() {
        QueryBudget.start(50);
        assertThat(QueryBudget.current()).isLessThanOrEqualTo(50).isPositive();
        QueryBudget.clear();
        assertThat(QueryBudget.remainingMillis()).isNull();
    }

    @Test
    void snapshotCanBeRestoredWithOriginalDeadline() {
        QueryBudget.startAtNanos(100, 1000);
        QueryBudget.Budget snapshot = QueryBudget.snapshot();
        QueryBudget.clear();
        assertThat(QueryBudget.remainingMillis()).isNull();

        QueryBudget.restore(snapshot);
        assertThat(QueryBudget.remainingMillis(50_000_000L)).isEqualTo(50);
        assertThat(QueryBudget.remainingMillis(100_000_000L)).isEqualTo(1);
    }

    @Test
    void restoreNullClearsBudget() {
        QueryBudget.start(100);
        QueryBudget.restore(null);
        assertThat(QueryBudget.current()).isNull();
    }

    @Test
    void currentUsesRemainingTimeAsStatementBudget() throws Exception {
        QueryBudget.start(20);
        Thread.sleep(1);
        assertThat(QueryBudget.current()).isLessThan(20).isPositive();
    }
}
