package com.am.server.config;

import com.am.server.common.QueryBudget;
import com.am.server.common.QueryObservation;
import com.mysql.cj.CancelQueryTaskImpl;
import com.mysql.cj.MysqlConnection;
import com.mysql.cj.NativeSession;
import com.mysql.cj.Query;
import com.mysql.cj.interceptors.QueryInterceptor;
import com.mysql.cj.log.Log;
import com.mysql.cj.protocol.Resultset;
import com.mysql.cj.protocol.ServerSession;

import java.util.Properties;
import java.util.function.Supplier;

/**
 * Connector/J SPI：控制台 SQL 观测与剩余预算超时。
 *
 * <p>只通过 JDBC URL 的 queryInterceptors 启用，不包装 DataSource，不改变连接池指标、事务或 unwrap。
 * 非控制台请求没有 {@link QueryObservation} 上下文，pre/post 直接放行；没有全局静态可变状态。
 * 非 MySQL 数据源不会加载此类（URL 不带 queryInterceptors），生产 Jar 的驱动类由 runtime 依赖提供。
 *
 * <p>同一条语句可能触发多次 pre/post：state 用 Query 实例配对、只计一次完成；
 * 客户端计时器在独立线程触发，不能依赖请求 ThreadLocal，故用 DeadlineCancelTask 留下超时事实。
 */
public final class QueryTimingInterceptor implements QueryInterceptor {

    private final QueryTimingState state = new QueryTimingState();

    @Override
    public QueryInterceptor init(MysqlConnection conn, Properties props, Log log) {
        return this;
    }

    @Override
    public <T extends Resultset> T preProcess(Supplier<String> sql, Query interceptedQuery) {
        QueryObservation observation = QueryObservation.current();
        if (observation == null || interceptedQuery == null) {
            return null;
        }

        // Connector/J 对同一 query 可能重复 preProcess：外层启动计时，内层跳过。
        Started current = state.current();
        if (current != null && current.query == interceptedQuery) {
            return null;
        }

        long startedAtNanos = System.nanoTime();
        Started started = state.start(observation, startedAtNanos, interceptedQuery);
        try {
            Long remaining = QueryBudget.remainingMillis();
            if (remaining != null) {
                long configured = interceptedQuery.getTimeoutInMillis();
                if (configured <= 0 || remaining < configured) {
                    interceptedQuery.setTimeoutInMillis(Math.max(1, remaining));
                }
                if (configured <= 0 || configured > remaining) {
                    started.timeoutTask = startDeadlineTask(interceptedQuery, started, remaining);
                }
            }
        } catch (RuntimeException e) {
            if (started.timeoutTask != null) {
                interceptedQuery.stopQueryTimer(started.timeoutTask, false, false);
            }
            state.restore(started.previous);
            throw e;
        }
        observation.beginQuery();
        return null;
    }

    @Override
    public <T extends Resultset> T postProcess(Supplier<String> sql, Query interceptedQuery, T originalResultSet, ServerSession serverSession) {
        Started started = state.current();
        if (started == null || started.query != interceptedQuery) {
            return originalResultSet;
        }

        // 原 SQL 执行成功时，回调里 originalResultSet 不应为 null；失败位由异常拦截器补记。
        long elapsed = System.nanoTime() - started.startedAtNanos;
        boolean failed = originalResultSet == null;
        boolean timedOut = started.timedOut || (failed && started.timeoutTask != null && !started.timeoutTask.cancel());
        started.observation.recordQuery(sql.get(), elapsed, failed, timedOut, timedOut);
        state.restore(started.previous);
        if (started.timeoutTask != null) {
            interceptedQuery.stopQueryTimer(started.timeoutTask, false, true);
        }
        interceptedQuery.setTimeoutInMillis(started.configuredTimeout);
        return originalResultSet;
    }

    @Override public boolean executeTopLevelOnly() { return true; }
    @Override public void destroy() { state.clear(); }

    private DeadlineCancelTask startDeadlineTask(Query query, Started started, long timeoutMillis) {
        NativeSession session = (NativeSession) query.getSession();
        DeadlineCancelTask task = new DeadlineCancelTask(query, started);
        session.getCancelTimer().schedule(task, timeoutMillis);
        return task;
    }

    private static final class QueryTimingState {
        private final ThreadLocal<Started> current = new ThreadLocal<>();

        Started current() { return current.get(); }

        void restore(Started previous) {
            if (previous == null) current.remove();
            else current.set(previous);
        }

        void clear() { current.remove(); }

        Started start(QueryObservation observation, long startedAtNanos, Query query) {
            Started s = new Started(observation, startedAtNanos, query, current.get());
            current.set(s);
            return s;
        }
    }

    private static final class Started {
        final QueryObservation observation;
        final long startedAtNanos;
        final Started previous;
        final Query query;
        final long configuredTimeout;
        CancelQueryTaskImpl timeoutTask;
        volatile boolean timedOut;

        Started(QueryObservation observation, long startedAtNanos, Query query, Started previous) {
            this.observation = observation;
            this.startedAtNanos = startedAtNanos;
            this.query = query;
            this.previous = previous;
            this.configuredTimeout = query.getTimeoutInMillis();
        }
    }

    /** 先置标记再调用驱动原有取消逻辑，超时标记不依赖请求线程上下文。 */
    private static final class DeadlineCancelTask extends CancelQueryTaskImpl {
        private final Started started;

        DeadlineCancelTask(Query query, Started started) {
            super(query);
            this.started = started;
        }

        @Override public void run() {
            started.timedOut = true;
            super.run();
        }
    }
}
