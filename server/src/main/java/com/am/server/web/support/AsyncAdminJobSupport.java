package com.am.server.web.support;

import org.slf4j.Logger;
import com.am.server.config.BackgroundExecutorConfig;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 管理端长任务（历史区间回填、逐日重算）统一后台化。
 *
 * <p>使用 {@code adminJobExecutor} 的有界队列，与分析报告池隔离。队列满抛
 * {@code TaskRejectedException}，由全局异常处理映成 503；已经接收的任务在独立后台线程执行，
 * 不再占用控制台 HTTP worker。作业状态只保留内存中，重启后即失效；适合幂等的 Admin 手动任务，
 * 不适合需要跨重启恢复的心智。Post 接口返回 202 + Location 头指向轮询地址。
 */
@Service
public class AsyncAdminJobSupport {

    private static final Logger log = LoggerFactory.getLogger(AsyncAdminJobSupport.class);
    private static final int MAX_JOBS = 128;
    private static final Duration RETENTION = Duration.ofMinutes(20);

    private final TaskExecutor executor;
    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();

    public AsyncAdminJobSupport(@Qualifier(BackgroundExecutorConfig.ADMIN_JOB_EXECUTOR) TaskExecutor executor) {
        this.executor = executor;
    }

    public Submitted submit(Supplier<Map<String, Object>> action) {
        evictExpired();
        if (jobs.size() >= MAX_JOBS) {
            evictExpired();
        }
        if (jobs.size() >= MAX_JOBS) {
            throw new org.springframework.core.task.TaskRejectedException("too many retained admin jobs");
        }
        String id = UUID.randomUUID().toString();
        Job job = new Job(id);
        jobs.put(id, job);
        try {
            executor.execute(() -> run(job, action));
        } catch (RuntimeException e) {
            jobs.remove(id);
            throw e;
        }
        return new Submitted(job.getId(), "/api/v1/admin/jobs/" + job.getId());
    }

    public Job get(String id) {
        Job j = jobs.get(id);
        return j == null ? null : j.snapshot();
    }

    @SuppressWarnings("unchecked")
    private void run(Job job, Supplier<Map<String, Object>> action) {
        job.start();
        try {
            job.complete(action.get());
        } catch (Exception e) {
            job.fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            log.warn("admin background job failed id={}", job.getId(), e);
        }
    }

    private void evictExpired() {
        Instant min = Instant.now().minus(RETENTION);
        jobs.entrySet().removeIf(e -> {
            AsyncAdminJobSupport.Status status = e.getValue().status;
            return (status == Status.SUCCEEDED || status == Status.FAILED)
                    && e.getValue().retenUntil().isBefore(min);
        });
    }

    /** 任务的生命周期快照，直接序列化为管理端轮询响应。 */
    public enum Status { PENDING, RUNNING, SUCCEEDED, FAILED }

    public static final class Job {
        private final String id;
        private final Instant createdAt = Instant.now();
        private volatile Status status = Status.PENDING;
        private volatile Instant finishedAt;
        private volatile Map<String, Object> result;
        private volatile String error;
        private volatile Instant retainUntil = Instant.now().plus(RETENTION);

        Job(String id) { this.id = id; }

        synchronized void start() {
            status = Status.RUNNING;
        }

        synchronized void complete(Map<String, Object> out) {
            result = out;
            status = Status.SUCCEEDED;
            finishedAt = Instant.now();
            retainUntil = finishedAt.plus(RETENTION);
        }

        synchronized void fail(String message) {
            error = message == null ? "" : message.substring(0, Math.min(512, message.length()));
            status = Status.FAILED;
            finishedAt = Instant.now();
            retainUntil = finishedAt.plus(RETENTION);
        }

        Instant retenUntil() { return retainUntil; }

        synchronized Job snapshot() {
            Job s = new Job(id);
            s.status = status;
            s.finishedAt = finishedAt;
            s.result = result;
            s.error = error;
            s.retainUntil = retainUntil;
            return s;
        }

        public String getId() { return id; }
        public Status getStatus() { return status; }
        public Instant getCreatedAt() { return createdAt; }
        public Instant getFinishedAt() { return finishedAt; }
        public Map<String, Object> getResult() { return result; }
        public String getError() { return error; }
    }

    public record Submitted(String id, String pollUrl) {}

    int retainedJobs() { return jobs.size(); }
}
