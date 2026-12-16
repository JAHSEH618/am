package com.am.server.common;

import org.junit.jupiter.api.Test;

import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.ResponseEntity;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerQueryTimeoutTest {

    @Test
    void recognisesMySqlMaxExecutionTimeAbortInCauseChain() {
        SQLException mysql = new SQLException("Query execution was interrupted, maximum statement execution time exceeded",
                "HY000", 3024);
        RuntimeException wrapped = new RuntimeException("could not execute query", new RuntimeException(mysql));
        assertThat(GlobalExceptionHandler.isQueryTimeout(wrapped)).isTrue();
        assertThat(GlobalExceptionHandler.isQueryTimeout(new RuntimeException(new SQLTimeoutException("t")))).isTrue();
    }

    @Test
    void otherSqlErrorsAreNotTimeouts() {
        SQLException lockWait = new SQLException("Lock wait timeout exceeded", "40001", 1205);
        assertThat(GlobalExceptionHandler.isQueryTimeout(new RuntimeException(lockWait))).isFalse();
        assertThat(GlobalExceptionHandler.isQueryTimeout(new IllegalStateException("x"))).isFalse();
    }

    @Test
    void cacheWaitMapsToQueryTimeoutCode() {
        ResponseEntity<R<Void>> response = new GlobalExceptionHandler()
                .handleOther(new CacheWaitTimeoutException("test", java.time.Duration.ofSeconds(1), new java.util.concurrent.TimeoutException()), null);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getCode()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
    }

    @Test
    void adminJobQueueFullMapsTo503WithRetryAfter() {
        ResponseEntity<R<Void>> response = new GlobalExceptionHandler()
                .handleTaskRejected(new TaskRejectedException("admin queue full"));

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody().getCode()).isEqualTo(ErrorCode.SERVER_BUSY);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo(OverloadFailures.RETRY_AFTER_SECONDS);
    }
}
