package com.am.server.web.support;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import com.am.server.common.CacheWaitTimeoutException;

/**
 * 读路径小缓存：TTL + single-flight。同一 key 过期后的并发请求只有一个去算，其余等同一份结果；
 * 条目数超过阈值时顺手清掉已过期的，不随选过的时间窗只增不减。
 *
 * <p>等待 single-flight 有 {@code waitTimeout} 上限；超时后有旧值返回旧值（stale-while-revalidate 的轻量版本），
 * 没有旧值抛 {@link CacheWaitTimeoutException}。loader 不被取消（它可能正在写 DB/算共享结果），失败不会让 future 永远卡住。
 * gz
 */
public final class TtlSingleFlightCache<K, V> {

    private static final int EVICT_THRESHOLD = 32;
    private static final Duration DEFAULT_WAIT_TIMEOUT = Duration.ofSeconds(5);

    private final Duration ttl;
    private final Duration waitTimeout;
    private final ConcurrentHashMap<K, Entry<V>> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<K, CompletableFuture<V>> inflight = new ConcurrentHashMap<>();

    private record Entry<V>(V value, Instant expiresAt) {}

    public TtlSingleFlightCache(Duration ttl) {
        this(ttl, DEFAULT_WAIT_TIMEOUT);
    }

    public TtlSingleFlightCache(Duration ttl, Duration waitTimeout) {
        if (ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must not be negative");
        }
        if (waitTimeout.isNegative() || waitTimeout.isZero()) {
            throw new IllegalArgumentException("waitTimeout must be positive");
        }
        this.ttl = ttl;
        this.waitTimeout = waitTimeout;
    }

    public V get(K key, Supplier<V> loader) {
        Entry<V> hit = cache.get(key);
        if (hit != null && hit.expiresAt().isAfter(Instant.now())) {
            return hit.value();
        }
        CompletableFuture<V> mine = new CompletableFuture<>();
        CompletableFuture<V> running = inflight.putIfAbsent(key, mine);
        if (running != null) {
            return await(key, running);
        }
        try {
            V value = loader.get();
            Instant now = Instant.now();
            cache.put(key, new Entry<>(value, now.plus(ttl)));
            if (cache.size() > EVICT_THRESHOLD) {
                cache.entrySet().removeIf(en -> !en.getValue().expiresAt().isAfter(now));
            }
            mine.complete(value);
            return value;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inflight.remove(key, mine);
        }
    }

    int size() {
        return cache.size();
    }

    private V await(K key, CompletableFuture<V> running) {
        try {
            return running.get(waitTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return staleOrTimeout(key, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return staleOrRuntime(key, new CompletionException(e));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof RuntimeException re) {
                return staleOrRuntime(key, re);
            }
            throw new CompletionException(cause);
        }
    }

    private V staleOrRuntime(K key, RuntimeException failure) {
        Entry<V> stale = cache.get(key);
        if (stale != null) {
            return stale.value();
        }
        throw failure;
    }

    private V staleOrTimeout(K key, TimeoutException timeout) {
        Entry<V> stale = cache.get(key);
        if (stale != null) {
            return stale.value();
        }
        throw new CacheWaitTimeoutException(key, waitTimeout, timeout);
    }

    /** 等待 single-flight 超时、且没有旧值可降级时抛出。 */
    public static final class CacheWaitTimeoutException extends com.am.server.common.CacheWaitTimeoutException {
        public CacheWaitTimeoutException(Object key, Duration waitTimeout, TimeoutException cause) {
            super(key, waitTimeout, cause);
        }
    }
}
