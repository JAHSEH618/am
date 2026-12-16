package com.am.server.web.support;

import com.am.server.common.QueryBudget;
import com.am.server.common.QueryObservation;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.LocalDateTime;

/**
 * 请求耗时观测（性能治理 §5.3「测量先行」）：慢请求 WARN + 环形缓冲，查询摘要随同记录；
 * 只给控制台读请求设请求级预算，agent 上报继续走自身超时与过载语义，异步 SSE 不统计。
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class ApiTimingFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiTimingFilter.class);
    private static final long SLOW_THRESHOLD_MS = 1000;
    private static final String ASYNC_LISTENER_REGISTERED_ATTR = ApiTimingFilter.class.getName() + ".listener";
    private static final String SYNC_BUDGET_CLEARED_ATTR = ApiTimingFilter.class.getName() + ".budget.cleared";

    private final SlowApiRecorder slowApiRecorder;

    public ApiTimingFilter(SlowApiRecorder slowApiRecorder) {
        this.slowApiRecorder = slowApiRecorder;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri.endsWith("/stream")) return true; // SSE 长连接不算慢查询
        if (isAsyncApiDispatch(request)) return Boolean.TRUE.equals(request.getAttribute(ASYNC_LISTENER_REGISTERED_ATTR));
        return !uri.startsWith("/api/v1/") || !"GET".equalsIgnoreCase(request.getMethod())
                || uri.startsWith("/api/v1/agent/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long start = now();
        QueryObservation observation = QueryObservation.start();
        try {
            if ("GET".equalsIgnoreCase(request.getMethod())) {
                long budgetMs = requestBudgetMs(request);
                if (budgetMs > 0) QueryBudget.start(budgetMs);
            }
            chain.doFilter(request, response);
        } finally {
            long elapsed = elapsedMs(start);
            QueryObservation.QuerySummary summary = observation.close();
            if (request.isAsyncStarted()) {
                if (request.getAttribute(ASYNC_LISTENER_REGISTERED_ATTR) == null) {
                    request.setAttribute(ASYNC_LISTENER_REGISTERED_ATTR, Boolean.TRUE);
                    SlowApiRecorderAsyncListener listener = new SlowApiRecorderAsyncListener(slowApiRecorder, request, start);
                    request.getAsyncContext().addListener(listener);
                }
                QueryBudget.clear();
            } else {
                QueryBudget.clear();
                recordIfSlow(request, response, elapsed, summary);
            }
        }
    }

    private void recordIfSlow(HttpServletRequest request, HttpServletResponse response, long elapsed,
                             QueryObservation.QuerySummary summary) {
        if (elapsed > SLOW_THRESHOLD_MS) {
            log.warn("slow api: {} {} took {}ms status={} sqlCount={} sqlTime={}ms errors={} timeout={} cancelled={} topSql={}",
                    request.getMethod(), request.getRequestURI(), elapsed, response.getStatus(),
                    summary.sqlCount(), summary.sqlTimeMs(), summary.errorCount(), summary.timeoutCount(),
                    summary.cancelledCount(), summary.slowestQueries());
            slowApiRecorder.record(new SlowApiRecorder.SlowApiEntry(
                    LocalDateTime.now(), request.getMethod(), request.getRequestURI(), request.getQueryString(),
                    elapsed, response.getStatus(), summary));

        }
    }

    private boolean isAsyncApiDispatch(HttpServletRequest request) {
        return request.getDispatcherType() == jakarta.servlet.DispatcherType.ASYNC
                && request.getRequestURI().startsWith("/api/v1/");
    }

    /** 注入时钟便于单测。 */
    long now() {
        return System.currentTimeMillis();
    }

    long elapsedMs(long start) {
        return now() - start;
    }

    int responseStatus(HttpServletResponse response) {
        return response.getStatus();
    }

    /** 审计详情有单独的 120s axios 超时；后台回填任务沿用后台语义，不参与控制台 20s 预算。 */
    long requestBudgetMs(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri.endsWith("/audit")) return 120000;
        if (uri.startsWith("/api/v1/admin/")) return 120000;
        if (uri.startsWith("/api/v1/agent/")) return 0;
        if (uri.endsWith("/stream")) return 0;
        if (uri.startsWith("/api/v1/")) return 20000;
        return 0;
    }

    static class SlowApiRecorderAsyncListener implements jakarta.servlet.AsyncListener {
        private final SlowApiRecorder recorder;
        private final HttpServletRequest request;
        private final long start;
        private boolean completed;
        SlowApiRecorderAsyncListener(SlowApiRecorder recorder, HttpServletRequest request, long start) {
            this.recorder = recorder;
            this.request = request;
            this.start = start;
        }
        @Override public void onComplete(jakarta.servlet.AsyncEvent event) {
            if (completed) return;
            completed = true;
            long elapsed = System.currentTimeMillis() - start;
            HttpServletResponse response = (HttpServletResponse) event.getSuppliedResponse();
            recorder.record(new SlowApiRecorder.SlowApiEntry(LocalDateTime.now(), request.getMethod(),
                    request.getRequestURI(), request.getQueryString(), elapsed, response.getStatus(), null));
            cleanup();
        }
        @Override public void onTimeout(jakarta.servlet.AsyncEvent event) { cleanup(); }
        @Override public void onError(jakarta.servlet.AsyncEvent event) { cleanup(); }
        @Override public void onStartAsync(jakarta.servlet.AsyncEvent event) { }
        private void cleanup() {
            request.removeAttribute(SlowApiRecorderAsyncListener.class.getName());
            QueryBudget.clear();
        }
    }
}
