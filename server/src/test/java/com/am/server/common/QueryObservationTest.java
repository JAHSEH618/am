package com.am.server.common;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class QueryObservationTest {

    @AfterEach
    void clear() {
        QueryObservation.start().close();
    }

    @Test
    void sqllogRecordsElapsedAndTimeouts() {
        QueryObservation obs = QueryObservation.start();
        obs.recordQuery("select 1", 1_000_000, false,  true,  false);
        obs.recordQuery("select 2", 2_000_000, true,   false, true);
        obs.recordQuery("select 3", 3_000_000, false,  false, false);
        QueryObservation.QuerySummary summary = obs.close();
        assertThat(summary.sqlCount()).isEqualTo(3);
        assertThat(summary.sqlTimeMs()).isEqualTo(6);
        assertThat(summary.maxQueryTimeMs()).isEqualTo(3);
        assertThat(summary.errorCount()).isEqualTo(1);
        assertThat(summary.timeoutCount()).isEqualTo(1);
        assertThat(summary.cancelledCount()).isEqualTo(1);
        assertThat(summary.slowestQueries()).extracting(QueryObservation.QuerySummaryEntry::sql)
                .containsExactly("select 3", "select 2", "select 1");
        assertThat(QueryObservation.current()).isNull();
    }

    @Test
    void exceptionAfterFailedPostProcessCountsOnce() {
        QueryObservation obs = QueryObservation.start();
        obs.beginQuery();
        obs.recordQuery("select 1", 1, true, false, false);
        obs.recordException(false, false);
        assertThat(obs.summary().errorCount()).isEqualTo(1);
    }

    @Test
    void failureFlagDoesNotLeakToNextQuery() {
        QueryObservation obs = QueryObservation.start();
        obs.beginQuery();
        obs.recordException(false, false);
        obs.beginQuery();
        obs.recordQuery("select 1", 1, false, false, false);
        assertThat(obs.summary().errorCount()).isEqualTo(1);
    }

    @Test
    void keepsOnlyEightSlowestQueries() {
        QueryObservation obs = QueryObservation.start();
        for (int i = 0; i < 20; i++) {
            obs.recordQuery("q" + i, 1000 + i, false, false, false);
        }
        QueryObservation.QuerySummary summary = obs.close();
        assertThat(summary.sqlCount()).isEqualTo(20);
        assertThat(summary.slowestQueries()).hasSize(8);
        assertThat(summary.slowestQueries().get(0).sql()).isEqualTo("q19");
    }
}
