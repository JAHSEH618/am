package com.am.server.web.support;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ApiTimingFilterTest {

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
        filter.doFilter(req, resp, (r,s) -> {});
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
        filter.doFilter(req, resp(), (r,s) -> {});
        assertThat(recorder.snapshot()).isEmpty();
    }

    private HttpServletResponse resp() { return mock(HttpServletResponse.class); }
}
