package com.am.server.web;

import com.am.server.aggregator.BaselineEventBackfillService;
import com.am.server.aggregator.DailySummaryAggregator;
import com.am.server.common.QueryBudget;
import com.am.server.common.R;
import com.am.server.domain.summary.DailySummaryRepository;
import com.am.server.web.support.AsyncAdminJobSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.dao.QueryTimeoutException;

import java.sql.SQLTransientConnectionException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AdminControllerTest {

    private final DailySummaryAggregator aggregator = mock(DailySummaryAggregator.class);
    private final DailySummaryRepository summaryRepository = mock(DailySummaryRepository.class);
    private final BaselineEventBackfillService baselineBackfill = mock(BaselineEventBackfillService.class);
    private final AsyncAdminJobSupport jobs = new AsyncAdminJobSupport(Runnable::run);
    private final AdminController controller = new AdminController(aggregator, summaryRepository, baselineBackfill, jobs);

    @AfterEach
    void clearThreadLocal() {
        QueryBudget.clear();
    }

    @Test
    void aggregateRangeFailureMarksJobFailedAndNamesFailedDate() {
        LocalDate broken = LocalDate.of(2026, 1, 2);
        when(aggregator.aggregate(any())).thenAnswer(inv -> {
            if (broken.equals(inv.getArgument(0))) {
                throw new IllegalStateException("db unavailable");
            }
            return 2;
        });

        ResponseEntity<R<AsyncAdminJobSupport.Submitted>> response = controller.aggregateRange(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 3));
        String id = response.getBody().getData().id();
        AsyncAdminJobSupport.Job job = jobs.get(id);

        assertThat(job.getStatus()).isEqualTo(AsyncAdminJobSupport.Status.FAILED);
        assertThat(job.getError()).contains("2026-01-02");
        verify(aggregator).aggregate(LocalDate.of(2026, 1, 1));
        verify(aggregator).aggregate(broken);
        verify(aggregator).aggregate(LocalDate.of(2026, 1, 3));
    }

    @Test
    void aggregateRangeResetsQueryBudgetForEveryDay() {
        String previous = System.getProperty("aiwatch.query.budget-ms");
        System.setProperty("aiwatch.query.budget-ms", "1000");
        List<Long> remaining = new ArrayList<>();
        try {
            when(aggregator.aggregate(any())).thenAnswer(invocation -> {
                remaining.add(QueryBudget.current());
                if (invocation.getArgument(0).equals(LocalDate.of(2026, 1, 1))) {
                    QueryBudget.start(1);
                }
                return 1;
            });

            controller.aggregateRange(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2));

            assertThat(remaining).hasSize(2);
            assertThat(remaining.get(1)).isGreaterThan(100);
        } finally {
            if (previous == null) System.clearProperty("aiwatch.query.budget-ms");
            else System.setProperty("aiwatch.query.budget-ms", previous);
        }
    }

    @Test
    void aggregateRangeStopsOnOverloadFailure() {
        AtomicInteger calls = new AtomicInteger();
        when(aggregator.aggregate(any())).thenAnswer(inv -> {
            calls.incrementAndGet();
            throw new RuntimeException(new SQLTransientConnectionException("pool exhausted"));
        });

        ResponseEntity<R<AsyncAdminJobSupport.Submitted>> response = controller.aggregateRange(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 3));
        AsyncAdminJobSupport.Job job = jobs.get(response.getBody().getData().id());

        assertThat(job.getStatus()).isEqualTo(AsyncAdminJobSupport.Status.FAILED);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void aggregateRangeStopsOnTimeoutFailure() {
        AtomicInteger calls = new AtomicInteger();
        when(aggregator.aggregate(any())).thenAnswer(inv -> {
            calls.incrementAndGet();
            throw new QueryTimeoutException("statement timeout");
        });

        ResponseEntity<R<AsyncAdminJobSupport.Submitted>> response = controller.aggregateRange(
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 3));
        AsyncAdminJobSupport.Job job = jobs.get(response.getBody().getData().id());

        assertThat(job.getStatus()).isEqualTo(AsyncAdminJobSupport.Status.FAILED);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void aggregateRangeStopsWhenTaskBudgetIsExhausted() throws Exception {
        String previous = System.getProperty("aiwatch.query.budget-ms");
        System.setProperty("aiwatch.query.budget-ms", "200");
        AtomicInteger calls = new AtomicInteger();
        try {
            when(aggregator.aggregate(any())).thenAnswer(inv -> {
                calls.incrementAndGet();
                Thread.sleep(300);
                return 1;
            });

            ResponseEntity<R<AsyncAdminJobSupport.Submitted>> response = controller.aggregateRange(
                    LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 3));
            AsyncAdminJobSupport.Job job = jobs.get(response.getBody().getData().id());

            assertThat(job.getStatus()).isEqualTo(AsyncAdminJobSupport.Status.FAILED);
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            if (previous == null) System.clearProperty("aiwatch.query.budget-ms");
            else System.setProperty("aiwatch.query.budget-ms", previous);
        }
    }

    @Test
    void aggregateRangeRejectsExcessivelyLargeWindows() {
        assertThatThrownBy(() -> controller.aggregateRange(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 1)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(aggregator);
    }

    @Test
    void backfillBaselineEventsRejectsExcessiveRangeEvenWhenReversed() {
        assertThatThrownBy(() -> controller.backfillBaselineEvents(LocalDate.of(2027, 1, 1), LocalDate.of(2026, 1, 1)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(baselineBackfill);
    }

    @Test
    void aggregateRangeProcessesReversedDatesInAscendingOrder() {
        List<LocalDate> calls = new ArrayList<>();
        when(aggregator.aggregate(any())).thenAnswer(inv -> {
            calls.add(inv.getArgument(0));
            return 1;
        });

        ResponseEntity<R<AsyncAdminJobSupport.Submitted>> response = controller.aggregateRange(
                LocalDate.of(2026, 1, 3), LocalDate.of(2026, 1, 1));
        AsyncAdminJobSupport.Job job = jobs.get(response.getBody().getData().id());
        assertThat(job.getStatus()).isEqualTo(AsyncAdminJobSupport.Status.SUCCEEDED);
        assertThat(job.getResult()).containsEntry("days_processed", 3);
        assertThat(calls).containsExactly(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 3));
    }
}
