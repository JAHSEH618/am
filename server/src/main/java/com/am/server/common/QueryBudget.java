package com.am.server.common;

public final class QueryBudget {
    private static final ThreadLocal<Budget> CURRENT = new ThreadLocal<>();
    private QueryBudget() {}

    /**
     * 为当前请求设置总 SQL 预算。语句剩余超时以请求起点为基准。
     */
    public static void start(long maxMillis) {
        CURRENT.set(new Budget(maxMillis, System.nanoTime()));
    }

    public static void set(long maxMillis) {
        start(maxMillis);
    }

    /** 未设置返回 null。过期返回至少 1ms，避免驱动把超时时长取整为 0（通常 0 表示禁用）。 */
    public static Long remainingMillis() {
        return remainingMillis(System.nanoTime());
    }

    static Long remainingMillis(long now) {
        Budget budget = CURRENT.get();
        if (budget == null) return null;
        return remainingMillis(budget, now);
    }

    public static Long current() {
        return remainingMillis();
    }

    public static void clear() {
        CURRENT.remove();
    }

    static Long remainingMillis(Budget budget, long now) {
        long elapsedNanos = now - budget.startedAtNanos;
        long remainingNanos = budget.maxMillis * 1_000_000L - elapsedNanos;
        return Math.max(1, remainingNanos / 1_000_000L);
    }

    public static void startAtNanos(long maxMillis, long startedAtNanos) {
        CURRENT.set(new Budget(maxMillis, startedAtNanos));
    }

    public record Budget(long maxMillis, long startedAtNanos) { }
}
