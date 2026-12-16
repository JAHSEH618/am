package com.am.server.web.support;

import com.am.server.common.QueryBudget;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ConsoleQueryBudgetFilterTest {

    @AfterEach
    void clear() {
        QueryBudget.clear();
    }

    @Test
    void setsBudgetForConsoleGetAndClearsAfter() throws Exception {
        ConsoleQueryBudgetFilter filter = new ConsoleQueryBudgetFilter();
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(req.getMethod()).thenReturn("GET");
        when(req.getRequestURI()).thenReturn("/api/v1/dashboard/overview");
        FilterChain chain = mock(FilterChain.class);
        doAnswer(inv -> {
            assertThat(QueryBudget.current()).isLessThanOrEqualTo(20000).isPositive();
            return null;
        }).when(chain).doFilter(req, resp);
        filter.doFilterInternal(req, resp, chain);
        assertThat(QueryBudget.current()).isNull();
    }

    @Test
    void skipsPostAndAgentPaths() throws Exception {
        ConsoleQueryBudgetFilter filter = new ConsoleQueryBudgetFilter();
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getMethod()).thenReturn("POST");
        assertThat(filter.shouldNotFilter(req)).isTrue();
        when(req.getMethod()).thenReturn("GET");
        when(req.getRequestURI()).thenReturn("/api/v1/agent/foo");
        assertThat(filter.shouldNotFilter(req)).isTrue();
    }

    @Test
    void skipsAdminAndAuditSoTimingFilterCanApplyLongerBudget() {
        ConsoleQueryBudgetFilter filter = new ConsoleQueryBudgetFilter();
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getMethod()).thenReturn("GET");
        when(req.getRequestURI()).thenReturn("/api/v1/admin/jobs/1");
        assertThat(filter.shouldNotFilter(req)).isTrue();
        when(req.getRequestURI()).thenReturn("/api/v1/audit/detail/audit");
        assertThat(filter.shouldNotFilter(req)).isTrue();
    }

    @Test
    void doesNotOverwriteExistingBudgetAndLeavesItInPlace() throws Exception {
        ConsoleQueryBudgetFilter filter = new ConsoleQueryBudgetFilter();
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(req.getMethod()).thenReturn("GET");
        when(req.getRequestURI()).thenReturn("/api/v1/dashboard/overview");
        QueryBudget.startAtNanos(120000, System.nanoTime());
        FilterChain chain = (r, s) -> assertThat(QueryBudget.current()).isGreaterThan(20000);
        filter.doFilterInternal(req, resp, chain);
        assertThat(QueryBudget.current()).isGreaterThan(20000);
    }
}
