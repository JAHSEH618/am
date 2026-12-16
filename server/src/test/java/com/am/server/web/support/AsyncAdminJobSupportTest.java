package com.am.server.web.support;

import com.am.server.config.BackgroundExecutorConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AsyncAdminJobSupportTest {

    @Test
    void submitReturnsHandleBeforeTheActionRuns() throws Exception {
        ThreadPoolTaskExecutor executor = new BackgroundExecutorConfig().adminJobExecutor();
        executor.initialize();
        try {
            AsyncAdminJobSupport support = new AsyncAdminJobSupport(executor);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AsyncAdminJobSupport.Submitted submitted = support.submit(() -> {
                try {
                    entered.countDown();
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return Map.of("ok", true);
            });

            assertThat(submitted.pollUrl()).isEqualTo("/api/v1/admin/jobs/" + submitted.id());
            awaitStatus(support, submitted.id(), AsyncAdminJobSupport.Status.RUNNING, job -> true, Duration.ofSeconds(5));
            assertThat(support.get(submitted.id()).getResult()).isNull();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            release.countDown();
            awaitStatus(support, submitted.id(), AsyncAdminJobSupport.Status.SUCCEEDED,
                    job -> job.getResult() != null && !job.getResult().isEmpty());
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void failuresAreExposedAsFailedJobsWithMessage() {
        AsyncAdminJobSupport support = new AsyncAdminJobSupport(Runnable::run);
        AsyncAdminJobSupport.Submitted submitted =
                support.submit(() -> { throw new IllegalStateException("backfill failed loudly"); });
        AsyncAdminJobSupport.Job job = support.get(submitted.id());
        assertThat(job.getStatus()).isEqualTo(AsyncAdminJobSupport.Status.FAILED);
        assertThat(job.getError()).contains("backfill failed loudly");
        assertThat(job.getFinishedAt()).isNotNull();
        assertThat(support.get("not-a-job")).isNull();
    }

    @Test
    void terminalJobsExpireButRunningJobsSurviveRetentionSweep() throws Exception {
        ThreadPoolTaskExecutor executor = new BackgroundExecutorConfig().adminJobExecutor();
        executor.initialize();
        AsyncAdminJobSupport support = new AsyncAdminJobSupport(executor);
        AsyncAdminJobSupport.Job old = new AsyncAdminJobSupport.Job("old");
        old.complete(Map.of("kind", "old"));
        setFinishedAt(old, Instant.now().minus(Duration.ofMinutes(30)));
        putJob(support, old);

        CountDownLatch release = new CountDownLatch(1);
        try {
            AsyncAdminJobSupport.Submitted running = support.submit(() -> {
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Map.of();
            });
            awaitStatus(support, running.id(), AsyncAdminJobSupport.Status.RUNNING, job -> true, Duration.ofSeconds(5));

            setFinishedAt(old, Instant.now().minus(Duration.ofHours(1)));
            support.submit(() -> Map.of("kind", "new"));
            assertThat(support.get(old.getId())).isNull();
            assertThat(support.get(running.id())).isNotNull();
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @Test
    void submittedJobHasUsefulJsonShape() throws Exception {
        AsyncAdminJobSupport support = new AsyncAdminJobSupport(Runnable::run);
        AsyncAdminJobSupport.Submitted submitted = support.submit(() -> Map.of("processed", 3));
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        String json = mapper.writeValueAsString(support.get(submitted.id()));
        assertThat(json).contains("\"id\":\"" + submitted.id() + "\"");
        assertThat(json).contains("\"status\":\"SUCCEEDED\"");
        assertThat(json).contains("\"createdAt\"");
        assertThat(json).contains("\"finishedAt\"");
        assertThat(json).contains("\"result\"");
        assertThat(json).contains("\"processed\":3");
    }

    @Test
    void rejectedSubmissionIsNotRetained() {
        AsyncAdminJobSupport support = new AsyncAdminJobSupport(task -> {
            throw new TaskRejectedException("queue full");
        });
        assertThatThrownBy(() -> support.submit(() -> Map.of()))
                .isInstanceOf(TaskRejectedException.class);
        assertThat(support.retainedJobs()).isZero();
    }

    private static void awaitStatus(AsyncAdminJobSupport support, String id,
                                    AsyncAdminJobSupport.Status expected,
                                    java.util.function.Predicate<AsyncAdminJobSupport.Job> extra) {
        awaitStatus(support, id, expected, extra, Duration.ofSeconds(5));
    }

    private static void awaitStatus(AsyncAdminJobSupport support, String id,
                                    AsyncAdminJobSupport.Status expected,
                                    java.util.function.Predicate<AsyncAdminJobSupport.Job> extra,
                                    Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        AsyncAdminJobSupport.Job job = null;
        while (Instant.now().isBefore(deadline)) {
            job = support.get(id);
            if (job != null && job.getStatus() == expected && extra.test(job)) return;
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        assertThat(job).as("job " + id + " should reach " + expected).isNotNull();
        assertThat(job.getStatus()).isEqualTo(expected);
        assertThat(extra.test(job)).isTrue();
    }

    private static void setFinishedAt(AsyncAdminJobSupport.Job job, Instant value) {
        try {
            java.lang.reflect.Field f = AsyncAdminJobSupport.Job.class.getDeclaredField("finishedAt");
            f.setAccessible(true);
            f.set(job, value);
            java.lang.reflect.Field r = AsyncAdminJobSupport.Job.class.getDeclaredField("retainUntil");
            r.setAccessible(true);
            r.set(job, value.plus(Duration.ofMinutes(20)));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static void putJob(AsyncAdminJobSupport support, AsyncAdminJobSupport.Job job) {
        try {
            java.lang.reflect.Field f = AsyncAdminJobSupport.class.getDeclaredField("jobs");
            f.setAccessible(true);
            ((java.util.Map<String, AsyncAdminJobSupport.Job>) f.get(support)).put(job.getId(), job);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
