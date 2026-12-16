package com.am.server.web;

import com.am.server.aggregator.BaselineEventBackfillService;
import com.am.server.aggregator.DailySummaryAggregator;
import com.am.server.common.QueryBudget;
import com.am.server.common.QueryObservation;
import com.am.server.common.R;
import com.am.server.common.OverloadFailures;
import com.am.server.domain.summary.DailySummary;
import com.am.server.domain.summary.DailySummaryRepository;
import com.am.server.web.support.AsyncAdminJobSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.ArrayList;
import java.time.temporal.ChronoUnit;

/**
 * 管理类后端运维接口
 * v2.0 起仅暴露日报手动触发与查询；后续 Phase 2/3 的"重算 / 回补 / 清理"任务都汇集到这里
 *
 * <p>长任务 POST 返回 202 + Location + {@code job_id}，客户端通过 GET jobs/{id} 轮询状态。
 * 任务本体在受控后台池运行，不占用 HTTP worker；submit 时有界队列满了按过载失败处理。
 * 这种状态不跨重启恢复，任务本身幂等（可重新 POST 同一日期范围）。</p>
 */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);
    static final int MAX_AGGREGATE_RANGE_DAYS = 92;

    private final DailySummaryAggregator aggregator;
    private final DailySummaryRepository summaryRepository;
    private final BaselineEventBackfillService baselineBackfill;
    private final AsyncAdminJobSupport jobs;

    public AdminController(DailySummaryAggregator aggregator,
                           DailySummaryRepository summaryRepository,
                           BaselineEventBackfillService baselineBackfill,
                           AsyncAdminJobSupport jobs) {
        this.aggregator = aggregator;
        this.summaryRepository = summaryRepository;
        this.baselineBackfill = baselineBackfill;
        this.jobs = jobs;
    }

    /**
     * 触发指定日期的 DailySummary 聚合。
     * <p>不传 date 默认聚合"昨天"（与定时任务口径一致）；传 today 也允许，但当日数据未收口，结果会偏低。</p>
     * <p>长任务异步提交；客户端收到 job_id 后通过 /api/v1/admin/jobs/{job_id} 查询。</p>
     */
    @PostMapping("/aggregate-daily")
    public ResponseEntity<R<AsyncAdminJobSupport.Submitted>> aggregateDaily(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        LocalDate target = date == null ? LocalDate.now().minusDays(1) : date;
        return submitJob(() -> {
            long t0 = System.currentTimeMillis();
            int users = aggregator.aggregate(target);
            long elapsed = System.currentTimeMillis() - t0;
            log.info("admin aggregate-daily date={} users={} elapsed={}ms", target, users, elapsed);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("date", target.toString());
            out.put("users_touched", users);
            out.put("elapsed_ms", elapsed);
            return out;
        });
    }

    /** 查看指定日期所有员工的 DailySummary，便于验收聚合结果 */
    @GetMapping("/daily-summary")
    public R<List<DailySummary>> listByDate(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return R.ok(summaryRepository.findByWorkDate(date));
    }

    /**
     * 一次性给 [from, to] 区间内 event 流缺失 baseline 的历史会话补
     * SESSION_OPEN / TOKEN_DELTA / MESSAGE_DELTA。
     * <p>使用场景：v2.7 / v2.8 期间客户端 backfill 上来的历史会话，event 流里只有 TOOL_CALL，
     * 导致按 event 切片的"项目透视 detail / 大盘 Top / 员工详情 Top 模型 / Top 项目"在历史
     * 窗口下全 0。<br>
     * 算法幂等：检查 ai_session_event 已有的 eventType，已有则跳过；多次跑同一区间无副作用。
     * 完成后会把涉及到的 work_date 喂给 daily_summary 异步重聚（debounce 15s）。</p>
     * <p>用法：
     * <pre>POST /api/v1/admin/backfill-baseline-events?from=2026-04-01&amp;to=2026-04-30</pre>
     * 响应 202 + job_id；轮询 /api/v1/admin/jobs/{id}。
     */
    @PostMapping("/backfill-baseline-events")
    public ResponseEntity<R<AsyncAdminJobSupport.Submitted>> backfillBaselineEvents(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        validateRange(from, to);
        long t0 = System.currentTimeMillis();
        return submitJob(() -> {
            BaselineEventBackfillService.BackfillResult r = baselineBackfill.backfill(from, to);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("from", r.from.toString());
            out.put("to", r.to.toString());
            out.put("sessions_scanned", r.sessionsScanned);
            out.put("session_opens_created", r.sessionOpensCreated);
            out.put("token_deltas_created", r.tokenDeltasCreated);
            out.put("message_deltas_created", r.messageDeltasCreated);
            out.put("dates_touched", r.affectedDates.size());
            out.put("elapsed_ms", System.currentTimeMillis() - t0);
            return out;
        });
    }

    private static void validateRange(LocalDate from, LocalDate to) {
        long days = Math.abs(ChronoUnit.DAYS.between(from, to)) + 1;
        if (days > MAX_AGGREGATE_RANGE_DAYS) {
            throw new IllegalArgumentException("date range supports at most " + MAX_AGGREGATE_RANGE_DAYS + " days per job");
        }
    }

    /**
     * 批量回填 [from, to] 区间内每一天的 daily_summary。
     * <p>使用场景：客户端 backfill 历史会话上来后，hourlyJob 只跑 today + yesterday，
     * 历史日期的 daily_summary 永远生不出来 → 员工数据选 4 月窗口全 0。这个端点用一次性
     * 把这段窗口扫一遍：每天调一次 {@link DailySummaryAggregator#aggregate}，幂等。</p>
     * <p>用法：
     * <pre>POST /api/v1/admin/aggregate-range?from=2026-04-01&amp;to=2026-04-30</pre>
     * 响应 202 + job_id；轮询 /api/v1/admin/jobs/{id}。
     * 后台任务不占用 HTTP 线程，避免长事务挤占线程池。</p>
     */
    @PostMapping("/aggregate-range")
    public ResponseEntity<R<AsyncAdminJobSupport.Submitted>> aggregateRange(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        if (from.isAfter(to)) {
            LocalDate tmp = from;
            from = to;
            to = tmp;
        }
        LocalDate finalFrom = from;
        LocalDate finalTo = to;
        validateRange(finalFrom, finalTo);
        return submitJob(() -> {
            int days = 0, totalUsers = 0;
            long t0 = System.currentTimeMillis();
            QueryBudget.Budget taskBudget = QueryBudget.snapshot();
            List<LocalDate> failedDays = new ArrayList<>();
            for (LocalDate d = finalFrom; !d.isAfter(finalTo); d = d.plusDays(1)) {
                QueryBudget.startAtNanos(perDayBudgetMs(taskBudget), System.nanoTime());
                try {
                    totalUsers += aggregator.aggregate(d);
                    days++;
                } catch (Exception e) {
                    if (OverloadFailures.isOverload(e)) {
                        throw e;
                    }
                    failedDays.add(d);
                    log.warn("aggregate-range: date={} failed reason={}", d, e.toString());
                }
            }
            long elapsed = System.currentTimeMillis() - t0;
            log.info("admin aggregate-range from={} to={} days={} users_total={} elapsed={}ms",
                    finalFrom, finalTo, days, totalUsers, elapsed);
            if (!failedDays.isEmpty()) {
                throw new IllegalStateException("aggregate-range failed for dates: " + failedDays);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("from", finalFrom.toString());
            out.put("to", finalTo.toString());
            out.put("days_processed", days);
            out.put("users_touched_total", totalUsers);
            out.put("elapsed_ms", elapsed);
            return out;
        });
    }

    /** 查询长任务状态。结果字段随任务类型不同而变化；FAILED 时 error 字段提供失败原因。 任务只保留 20 分钟（见 {@link AsyncAdminJobSupport#RETENTION}）。 */
    @GetMapping("/jobs/{id}")
    public ResponseEntity<R<AsyncAdminJobSupport.Job>> job(@PathVariable String id) {
        AsyncAdminJobSupport.Job job = jobs.get(id);
        if (job == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(R.fail(40401, "job not found or expired"));
        }
        return ResponseEntity.ok(R.ok(job));
    }

    private ResponseEntity<R<AsyncAdminJobSupport.Submitted>> submitJob(Supplier<Map<String, Object>> task) {
        AsyncAdminJobSupport.Submitted submitted = jobs.submit(() -> {
            // 后台任务不在请求线程：按任务自身 deadline 打开查询预算，结束后清理 ThreadLocal。
            long budgetMs = queryBudgetMs();
            QueryBudget.start(budgetMs);
            QueryObservation observation = QueryObservation.start();
            try {
                return task.get();
            } finally {
                observation.close();
                QueryBudget.clear();
            }
        });
        return ResponseEntity.accepted()
                .location(URI.create(submitted.pollUrl()))
                .body(R.ok(submitted));
    }

    private static long queryBudgetMs() {
        return Long.getLong("aiwatch.query.budget-ms", 30000L);
    }

    private static long perDayBudgetMs(QueryBudget.Budget taskBudget) {
        long configured = queryBudgetMs();
        if (taskBudget == null) {
            return configured;
        }
        long elapsedNanos = System.nanoTime() - taskBudget.startedAtNanos();
        long remainingNanos = taskBudget.maxMillis() * 1_000_000L - elapsedNanos;
        if (remainingNanos <= 0) {
            throw new IllegalStateException("aggregate-range task query budget exhausted");
        }
        long remainingMs = Math.max(1, remainingNanos / 1_000_000L);
        return Math.min(configured, remainingMs);
    }
}
