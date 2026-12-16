package com.am.server.web.support;

import com.am.server.common.QueryBudget;
import com.am.server.common.QueryObservation;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ApiTimingFilterTest {

    @AfterEach
    void clearBudget() {
        QueryBudget.clear();
    }

    @Test
    void registeredAsComponent() {
        assertThat(ApiTimingFilter.class.isAnnotationPresent(Component.class)).isTrue();
    }

    @Test
    void noSlowRequestNothingRecorded() throws Exception {
        SlowApiRecorder recorder = new SlowApiRecorder();
        ApiTimingFilter filter = new ApiTimingFilter(recorder);
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(req.getRequestURI()).thenReturn("/api/v1/dashboard/overview");
        when(req.getMethod()).thenReturn("GET");
        when(resp.getStatus()).thenReturn(200);
        filter.doFilter(req, resp, (r, s) -> {});
        assertThat(recorder.snapshot()).isEmpty();
    }

    @Test
    void slowRequestRecordsPathAndStatus() throws Exception {
        SlowApiRecorder recorder = new SlowApiRecorder();
        ApiTimingFilter filter = new ApiTimingFilter(recorder) {
            @Override long now() { return 1_000_000_000L; }
            @Override long elapsedMs(long start) { return 1001; }
        };
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(req.getRequestURI()).thenReturn("/api/v1/dashboard/overview");
        when(req.getMethod()).thenReturn("GET");
        when(req.getQueryString()).thenReturn("window=30d");
        when(resp.getStatus()).thenReturn(504);
        filter.doFilter(req, resp, (r, s) -> {});
        assertThat(recorder.snapshot()).hasSize(1);
        SlowApiRecorder.SlowApiEntry entry = recorder.snapshot().get(0);
        assertThat(entry.path()).isEqualTo("/api/v1/dashboard/overview");
        assertThat(entry.method()).isEqualTo("GET");
        assertThat(entry.durationMs()).isEqualTo(1001);
        assertThat(entry.status()).isEqualTo(504);
        assertThat(entry.query()).isEqualTo("window=30d");
    }

    @Test
    void ignoresNonApiRequests() throws Exception {
        SlowApiRecorder recorder = new SlowApiRecorder();
        ApiTimingFilter filter = new ApiTimingFilter(recorder) {
            @Override long now() { return 0; }
            @Override long elapsedMs(long start) { return 10000; }
        };
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRequestURI()).thenReturn("/other");
        filter.doFilter(req, resp(), (r, s) -> {});
        assertThat(recorder.snapshot()).isEmpty();
    }

    @Test
    void asyncDispatchRestoresBudgetAndRecordsOnce() throws Exception {
        SlowApiRecorder recorder = new SlowApiRecorder();
        ApiTimingFilter filter = new ApiTimingFilter(recorder) {
            @Override long now() { return 1000; }
            @Override long elapsedMs(long start) { return 1500; }
        };
        HttpServletRequest req = request("/api/v1/dashboard/overview");
        HttpServletResponse resp = mock(HttpServletResponse.class);
        AsyncContext asyncContext = mock(AsyncContext.class);
        when(req.getAsyncContext()).thenReturn(asyncContext);
        AtomicBoolean async = new AtomicBoolean(true);
        when(req.isAsyncStarted()).thenAnswer(inv -> async.get());
        FilterChain first = (r, s) -> {
            QueryObservation.current().recordQuery("select 1", 1_000_000, false, false, false);
            async.set(true);
        };
        filter.doFilter(req, resp, first);
        assertThat(QueryBudget.current()).isNull();
        assertThat(req.getAttribute(ApiTimingFilter.class.getName() + ".state")).isNotNull();

        async.set(false);
        FilterChain second = (r, s) -> {
            assertThat(QueryBudget.current()).isLessThanOrEqualTo(20000).isPositive();
            QueryObservation.current().recordQuery("select 2", 2_000_000, false, false, false);
        };
        filter.doFilter(req, resp, second);
        assertThat(QueryBudget.current()).isNull();
        assertThat(recorder.snapshot()).hasSize(1);
        assertThat(recorder.snapshot().get(0).querySummary().sqlCount()).isEqualTo(2);
        assertThat(recorder.snapshot().get(0).querySummary().sqlTimeMs()).isEqualTo(3);
        assertThat(req.getAttribute(ApiTimingFilter.class.getName() + ".state")).isNull();

        ArgumentCaptor<AsyncListener> listenerCaptor = ArgumentCaptor.forClass(AsyncListener.class);
        verify(asyncContext).addListener(listenerCaptor.capture());
        AsyncEvent event = new AsyncEvent(asyncContext, req, resp, null);
        listenerCaptor.getValue().onComplete(event);
        assertThat(recorder.snapshot()).hasSize(1);
    }

    @Test
    void asyncErrorCleansUpAndRecords() throws Exception {
        SlowApiRecorder recorder = new SlowApiRecorder();
        ApiTimingFilter filter = new ApiTimingFilter(recorder) {
            @Override long now() { return 1000; }
            @Override long elapsedMs(long start) { return 1500; }
        };
        HttpServletRequest req = request("/api/v1/dashboard/overview");
        HttpServletResponse resp = mock(HttpServletResponse.class);
        AsyncContext asyncContext = mock(AsyncContext.class);
        when(req.getAsyncContext()).thenReturn(asyncContext);
        when(req.isAsyncStarted()).thenReturn(true);
        filter.doFilter(req, resp, (r, s) -> {});
        ArgumentCaptor<AsyncListener> captor = ArgumentCaptor.forClass(AsyncListener.class);
        verify(asyncContext).addListener(captor.capture());
        captor.getValue().onError(new AsyncEvent(asyncContext, req, resp, null));
        assertThat(QueryBudget.current()).isNull();
        assertThat(req.getAttribute(ApiTimingFilter.class.getName() + ".state")).isNull();
        assertThat(recorder.snapshot()).hasSize(1);
    }

    @Test
    void asyncTimeoutCleansUpAndRecords() throws Exception {
        SlowApiRecorder recorder = new SlowApiRecorder();
        ApiTimingFilter filter = new ApiTimingFilter(recorder) {
            @Override long now() { return 1000; }
            @Override long elapsedMs(long start) { return 1500; }
        };
        HttpServletRequest req = request("/api/v1/dashboard/overview");
        HttpServletResponse resp = mock(HttpServletResponse.class);
        AsyncContext asyncContext = mock(AsyncContext.class);
        when(req.getAsyncContext()).thenReturn(asyncContext);
        when(req.isAsyncStarted()).thenReturn(true);
        filter.doFilter(req, resp, (r, s) -> {});
        ArgumentCaptor<AsyncListener> captor = ArgumentCaptor.forClass(AsyncListener.class);
        verify(asyncContext).addListener(captor.capture());
        AsyncEvent event = new AsyncEvent(asyncContext, req, resp, null);
        captor.getValue().onTimeout(event);
        assertThat(QueryBudget.current()).isNull();
        assertThat(req.getAttribute(ApiTimingFilter.class.getName() + ".state")).isNull();
        assertThat(recorder.snapshot()).hasSize(1);
    }

    @Test
    void adminAndAuditUseLongerBudget() {
        ApiTimingFilter filter = new ApiTimingFilter(new SlowApiRecorder());
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRequestURI()).thenReturn("/api/v1/admin/jobs/1");
        assertThat(filter.requestBudgetMs(req)).isEqualTo(120000);
        when(req.getRequestURI()).thenReturn("/api/v1/audit/detail/audit");
        assertThat(filter.requestBudgetMs(req)).isEqualTo(120000);
        when(req.getRequestURI()).thenReturn("/api/v1/dashboard/overview");
        assertThat(filter.requestBudgetMs(req)).isEqualTo(20000);
    }

    private HttpServletResponse resp() { return mock(HttpServletResponse.class); }

    private HttpServletRequest request(String uri) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        Map<String, Object> attrs = new HashMap<>();
        when(req.getRequestURI()).thenReturn(uri);
        when(req.getMethod()).thenReturn("GET");
        when(req.getAttribute(anyString())).thenAnswer(inv -> attrs.get(inv.getArgument(0)));
        doAnswer(inv -> { attrs.put(inv.getArgument(0), inv.getArgument(1)); return null; })
                .when(req).setAttribute(anyString(), any());
        doAnswer(inv -> { attrs.remove(inv.getArgument(0)); return null; })
                .when(req).removeAttribute(anyString());
        return req;
    }
}
