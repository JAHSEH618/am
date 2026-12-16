package com.am.server.web.support;

import com.am.server.common.QueryBudget;
import com.am.server.common.QueryObservation;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 请求耗时观测（性能治理 §5.3「测量先行」）：慢请求 WARN + 环形缓冲，查询摘要随同记录；
 * 只给控制台读请求设请求级预算，agent 上报继续走自身超时与过载语义，异步 SSE 不统计。
 *
 * <p>异步请求在初始线程退出前保存预算快照，ASYNC 分发恢复后再清线程副本；完成/超时/错误统一清上下文，
 * 避免工作线程复用时泄漏。客户端断开不会自动取消已开始的 MySQL 语句；预算/语句超时负责回收，
 * 异步完成/超时/错误只清理观测上下文，不保证中断正在执行的语句。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class ApiTimingFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiTimingFilter.class);
    private static final long SLOW_THRESHOLD_MS = 1000;
    private static final String STATE_ATTR = ApiTimingFilter.class.getName() + ".state";
    private static final String LISTENER_ATTR = ApiTimingFilter.class.getName() + ".listener";

    private final SlowApiRecorder slowApiRecorder;

    public ApiTimingFilter(SlowApiRecorder slowApiRecorder) {
        this.slowApiRecorder = slowApiRecorder;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri.endsWith("/stream")) return true; // SSE 长连接不算慢查询
        if (!uri.startsWith("/api/v1/") || !"GET".equalsIgnoreCase(request.getMethod())
                || uri.startsWith("/api/v1/agent/")) return true;
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        RequestState state = (RequestState) request.getAttribute(STATE_ATTR);
        boolean initial = state == null;
        if (initial) {
            state = new RequestState(request, response, now());
            long budgetMs = requestBudgetMs(request);
            if (budgetMs > 0) QueryBudget.start(budgetMs);
            state.budget = QueryBudget.snapshot();
            request.setAttribute(STATE_ATTR, state);
        } else {
            QueryBudget.restore(state.budget);
        }
        QueryObservation observation = QueryObservation.start();
        try {
            chain.doFilter(request, response);
        } finally {
            long elapsed = elapsedMs(state.start);
            QueryObservation.QuerySummary summary = observation.close();
            state.addSummary(summary);
            if (request.isAsyncStarted()) {
                registerListenerIfNeeded(request, state);
                QueryBudget.clear();
            } else {
                long totalElapsed = elapsedMs(state.start);
                state.recordOnce(request, response, totalElapsed, state.mergedSummary());
                cleanup(request, state);
            }
        }
    }

    private void registerListenerIfNeeded(HttpServletRequest request, RequestState state) {
        if (request.getAttribute(LISTENER_ATTR) == null) {
            request.setAttribute(LISTENER_ATTR, Boolean.TRUE);
            request.getAsyncContext().addListener(state.listener);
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

    private void cleanup(HttpServletRequest request, RequestState state) {
        request.removeAttribute(STATE_ATTR);
        request.removeAttribute(LISTENER_ATTR);
        QueryBudget.clear();
    }

    private final class RequestState {
        private final HttpServletRequest request;
        private final HttpServletResponse response;
        private final long start;
        private QueryBudget.Budget budget;
        private final List<QueryObservation.QuerySummary> summaries = new ArrayList<>();
        private final AtomicBoolean recorded = new AtomicBoolean();
        private final AsyncListener listener = new AsyncListener() {
            @Override public void onComplete(AsyncEvent event) {
                long elapsed = elapsedMs(start);
                HttpServletResponse supplied = (HttpServletResponse) event.getSuppliedResponse();
                recordOnce(request, supplied != null ? supplied : response, elapsed, mergedSummary());
                cleanup(request, RequestState.this);
            }
            @Override public void onTimeout(AsyncEvent event) { onComplete(event); }
            @Override public void onError(AsyncEvent event) { onComplete(event); }
            @Override public void onStartAsync(AsyncEvent event) {
                event.getAsyncContext().addListener(this);
            }
        };

        RequestState(HttpServletRequest request, HttpServletResponse response, long start) {
            this.request = request;
            this.response = response;
            this.start = start;
        }

        void recordOnce(HttpServletRequest request, HttpServletResponse response, long elapsed,
                        QueryObservation.QuerySummary summary) {
            if (recorded.compareAndSet(false, true)) {
                recordIfSlow(request, response, elapsed, summary);
            }
        }

        synchronized void addSummary(QueryObservation.QuerySummary summary) {
            if (summary != null) summaries.add(summary);
        }

        synchronized QueryObservation.QuerySummary mergedSummary() {
            if (summaries.isEmpty()) return null;
            if (summaries.size() == 1) return summaries.get(0);
            int sqlCount = 0, errorCount = 0, timeoutCount = 0, cancelledCount = 0;
            long sqlTime = 0, maxQuery = 0;
            List<QueryObservation.QuerySummaryEntry> entries = new ArrayList<>();
            for (QueryObservation.QuerySummary s : summaries) {
                sqlCount += s.sqlCount();
                errorCount += s.errorCount();
                timeoutCount += s.timeoutCount();
                cancelledCount += s.cancelledCount();
                sqlTime += s.sqlTimeMs();
                maxQuery = Math.max(maxQuery, s.maxQueryTimeMs());
                entries.addAll(s.slowestQueries());
            }
            entries.sort(Comparator.comparingLong(QueryObservation.QuerySummaryEntry::elapsedNanos).reversed());
            if (entries.size() > 8) entries = new ArrayList<>(entries.subList(0, 8));
            return new QueryObservation.QuerySummary(sqlCount, errorCount, timeoutCount, cancelledCount,
                    sqlTime, maxQuery, entries);
        }
    }
}
