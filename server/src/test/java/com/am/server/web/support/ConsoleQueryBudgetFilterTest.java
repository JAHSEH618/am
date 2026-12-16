package com.am.server.web.support;

import com.am.server.common.QueryBudget;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ConsoleQueryBudgetFilterTest {

    @Test
    void setsBudgetForConsoleGetAndClearsAfter() throws Exception {
        ConsoleQueryBudgetFilter filter = new ConsoleQueryBudgetFilter();
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(req.getMethod()).thenReturn("GET");
        when(req.getRequestURI()).thenReturn("/api/v1/dashboard/overview");
        doAnswer(inv -> {
            assertThat(QueryBudget.current()).isLessThanOrEqualTo(20000).isPositive();
            return null;
        }).when(chain()).doFilter(req, resp);
        filter.doFilterInternal(req, resp, chain());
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

    private FilterChain chain() { return mock(FilterChain.class); }
}
