package com.am.server.common;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 请求级 SQL 观测上下文。只记录在请求线程内执行且是控制台请求；后台任务自然为 null。
 * SQL 文本只保留参数化语句（Hibernate/JDBC prepared statement），错误消息截断，内存占用有界。
 */
public final class QueryObservation {

    private static final ThreadLocal<QueryObservation> CURRENT = new ThreadLocal<>();
    private static final int MAX_RECORDED_QUERIES = 8;

    private long sqlTimeNanos;
    private int sqlCount;
    private int errorCount;
    private int timeoutCount;
    private int cancelledCount;
    private final List<QuerySummaryEntry> slowest = new ArrayList<>();
    private boolean lastQueryFailed;
    private boolean lastQueryTimedOut;
    private boolean errorRecordedForCurrentQuery;
    private boolean lastQueryCancelled;

    public static QueryObservation start() {
        QueryObservation obs = new QueryObservation();
        CURRENT.set(obs);
        return obs;
    }

    public static QueryObservation current() {
        return CURRENT.get();
    }

    public QuerySummary close() {
        if (CURRENT.get() == this) {
            CURRENT.remove();
        }
        return summary();
    }

    public void beginQuery() {
        lastQueryFailed = false;
        lastQueryTimedOut = false;
        lastQueryCancelled = false;
        errorRecordedForCurrentQuery = false;
    }

    public void recordException(boolean timeout, boolean userCancel) {
        if (timeout && !lastQueryTimedOut) timeoutCount++;
        if (userCancel && !lastQueryCancelled) cancelledCount++;
        if (!lastQueryFailed) errorCount++;
        errorRecordedForCurrentQuery = true;
        lastQueryFailed = true;
        lastQueryTimedOut |= timeout;
        lastQueryCancelled |= userCancel;
    }

    public void recordQuery(String sql, long elapsedNanos, boolean failed, boolean timedOut, boolean cancelled) {
        sqlCount++;
        sqlTimeNanos += elapsedNanos;
        boolean alreadyFailed = lastQueryFailed || errorRecordedForCurrentQuery;
        if (failed && !alreadyFailed) errorCount++;
        if (timedOut && !lastQueryTimedOut) timeoutCount++;
        if (cancelled && !lastQueryCancelled) cancelledCount++;
        lastQueryFailed |= failed;
        lastQueryTimedOut |= timedOut;
        lastQueryCancelled |= cancelled;

        QuerySummaryEntry entry = new QuerySummaryEntry(
                abbreviate(sql), elapsedNanos, failed, timedOut, cancelled);
        if (slowest.size() < MAX_RECORDED_QUERIES) {
            slowest.add(entry);
            return;
        }
        int minIndex = 0;
        for (int i = 1; i < slowest.size(); i++) {
            if (slowest.get(i).elapsedNanos < slowest.get(minIndex).elapsedNanos) minIndex = i;
        }
        if (elapsedNanos > slowest.get(minIndex).elapsedNanos) {
            slowest.set(minIndex, entry);
        }
    }

    public QuerySummary summary() {
        List<QuerySummaryEntry> sorted = new ArrayList<>(slowest);
        sorted.sort(Comparator.comparingLong(QuerySummaryEntry::elapsedNanos).reversed());
        return new QuerySummary(sqlCount, errorCount, timeoutCount, cancelledCount,
                nanosToMillis(sqlTimeNanos), nanosToMillis(maxElapsed()), sorted);
    }

    private long maxElapsed() {
        long max = 0;
        for (QuerySummaryEntry e : slowest) max = Math.max(max, e.elapsedNanos);
        return max;
    }

    private static long nanosToMillis(long nanos) {
        return nanos / 1_000_000;
    }

    private static String abbreviate(String sql) {
        if (sql == null) return "";
        String normalized = sql.replaceAll("\\s+", " ").trim();
        return normalized.length() <= 4000 ? normalized : normalized.substring(0, 4000);
    }

    public record QuerySummary(
            int sqlCount, int errorCount, int timeoutCount, int cancelledCount,
            long sqlTimeMs, long maxQueryTimeMs,
            List<QuerySummaryEntry> slowestQueries) {}

    public record QuerySummaryEntry(
            String sql, long elapsedNanos, boolean failed, boolean timedOut, boolean cancelled) {}
}
