package io.github.marutabis5.copilotviewer.service;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.repository.UsageRepository;
import io.github.marutabis5.copilotviewer.infrastructure.database.DatabaseUsageRepository;
import io.github.marutabis5.copilotviewer.infrastructure.github.GitHubApiConcurrencyConfig;
import io.github.marutabis5.copilotviewer.infrastructure.github.GitHubApiUsageRepository;
import jakarta.annotation.Resource;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

/**
 * Application service that orchestrates input validation, repository selection,
 * and structured logging for Copilot AI credit usage look-ups.
 *
 * <h2>Repository selection</h2>
 * <ul>
 *   <li>Current month (UTC) → {@link GitHubApiUsageRepository} (real-time; never persisted)</li>
 *   <li>Past month → {@link DatabaseUsageRepository} (PostgreSQL read-through cache),
 *       or {@link GitHubApiUsageRepository} followed by cache overwrite when force-refreshing</li>
 * </ul>
 */
@ApplicationScoped
public class CopilotUsageService {

    private static final Logger LOG = Logger.getLogger(CopilotUsageService.class);
    private static final int LOGIN_MAX_LENGTH = 39;   // GitHub hard limit
    private static final DateTimeFormatter YEAR_MONTH_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM");

    @Inject
    GitHubApiUsageRepository apiRepository;

    @Inject
    DatabaseUsageRepository databaseRepository;

    @Inject
    @ConfigProperty(name = "github.org")
    String org;

    @Resource(lookup = GitHubApiConcurrencyConfig.COORDINATOR_EXECUTOR_JNDI_NAME)
    ManagedExecutorService managedExecutorService;

    /** Optional executor override for unit tests running outside a Jakarta EE container. */
    ExecutorService executorServiceOverride;

    Clock clock = Clock.systemUTC();

    /**
     * Validates inputs, selects the appropriate repository, fetches usage,
     * and logs structured audit information.
     *
     * <p>When {@code forceRefresh} is {@code true} for a past month, the GitHub API
     * is queried directly and the cached database entry is overwritten. Current-month
     * lookups always query the GitHub API and are never persisted.</p>
     *
     * @param loginRaw     raw login string entered by the user (trimmed internally)
     * @param yearMonthRaw raw year-month string in {@code YYYY-MM} format
     * @param forceRefresh whether to bypass the cache for a past month and refresh from the API
     * @return non-null {@link MonthlyUsageReport} (may be empty if no usage was recorded)
     * @throws ValidationException  if any input fails validation
     * @throws GitHubApiException   if the upstream API call fails after all retries
     */
    public MonthlyUsageReport findUsage(String loginRaw, String yearMonthRaw, boolean forceRefresh) {
        String login    = validateLogin(loginRaw);
        YearMonth currentMonth = currentYearMonth();
        YearMonth ym    = validateYearMonth(yearMonthRaw, currentMonth);
        String orgValue = validateOrg(org);
        LOG.infof("Usage query started: org=%s, user=%s, yearMonth=%s, forceRefresh=%s",
                orgValue, login, ym, forceRefresh);
        long startNs = System.nanoTime();

        boolean isCurrentMonthForRouting = ym.equals(currentMonth);
        MonthlyUsageReport report;
        if (isCurrentMonthForRouting) {
            report = findCurrentMonthUsageParallel(apiRepository, orgValue, login, ym);
        } else if (forceRefresh) {
            report = databaseRepository.save(apiRepository.findByOrgAndUserAndMonth(orgValue, login, ym));
        } else {
            report = databaseRepository.findByOrgAndUserAndMonth(orgValue, login, ym);
        }

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        LOG.infof("Usage query completed: org=%s, user=%s, yearMonth=%s, source=%s, "
                        + "activeDays=%d, totalGrossQuantity=%.4f, elapsedMs=%d",
                orgValue, login, ym,
                report.getDataSource(),
                report.getDailyUsages().size(),
                report.getTotalGrossQuantity(),
                elapsedMs);

        return report;
    }

    private MonthlyUsageReport findCurrentMonthUsageParallel(
            UsageRepository repository, String orgValue, String login, YearMonth ym) {
        return executeWithExecutor(executor -> {
            CompletionService<Object> completionService = new ExecutorCompletionService<>(executor);
            List<Future<Object>> futures = new ArrayList<>(2);
            MonthlyUsageReport usageReport = null;
            Optional<BigDecimal> includedCredits = null;
            boolean completedNormally = false;
            try {
                futures.add(completionService.submit(() ->
                        repository.findByOrgAndUserAndMonth(orgValue, login, ym)));
                futures.add(completionService.submit(() ->
                        fetchIncludedCredits(orgValue, login, ym)));

                for (int completed = 0; completed < futures.size(); completed++) {
                    Future<Object> finished = completionService.take();
                    Object value = finished.get();
                    if (value instanceof MonthlyUsageReport r) {
                        usageReport = r;
                    } else {
                        @SuppressWarnings("unchecked")
                        Optional<BigDecimal> credits = (Optional<BigDecimal>) value;
                        includedCredits = credits;
                    }
                }
                completedNormally = true;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Usage query was interrupted");
            } catch (ExecutionException ex) {
                GitHubApiUsageRepository.rethrowUnwrapped(
                        ex, "Unexpected error while fetching usage data");
            } finally {
                if (!completedNormally) {
                    cancelPending(futures);
                }
            }

            if (!ym.equals(currentYearMonth())) {
                return new MonthlyUsageReport(usageReport.getOrg(), usageReport.getLogin(), usageReport.getYearMonth(),
                        usageReport.getDailyUsages(), usageReport.getFetchedAt(),
                        usageReport.getCoverageEndDate(),
                        null, false,
                        usageReport.getUserBudgetCapacityCredits(),
                        usageReport.getUserBudgetConsumedCredits(),
                        usageReport.isUniversalBudget(),
                        usageReport.isUserBudgetLookupUnavailable(),
                        usageReport.isPreventFurtherUserBudgetUsage(),
                        usageReport.getDataSource());
            }
            if (includedCredits.isEmpty()) {
                LOG.warnf("Copilot billing information is unavailable; "
                                + "seat included credits cannot be determined: org=%s, user=%s, yearMonth=%s",
                        orgValue, login, ym);
            }
            return new MonthlyUsageReport(usageReport.getOrg(), usageReport.getLogin(), usageReport.getYearMonth(),
                    usageReport.getDailyUsages(), usageReport.getFetchedAt(),
                    usageReport.getCoverageEndDate(),
                    includedCredits.orElse(null), includedCredits.isEmpty(),
                    usageReport.getUserBudgetCapacityCredits(),
                    usageReport.getUserBudgetConsumedCredits(),
                    usageReport.isUniversalBudget(),
                    usageReport.isUserBudgetLookupUnavailable(),
                    usageReport.isPreventFurtherUserBudgetUsage(),
                    usageReport.getDataSource());
        });
    }

    private Optional<BigDecimal> fetchIncludedCredits(String orgValue, String login, YearMonth ym) {
        return apiRepository.findCopilotBillingInfoForPerUser(orgValue)
                .map(billingInfo -> {
                    validatePlanType(billingInfo, ym);
                    return apiRepository.findCopilotSeatAssignmentDate(orgValue, login)
                            .map(date -> PoolCapacityCalculator.calculateSeatCredits(
                                    billingInfo.getPlanType(), date, ym))
                            .orElse(BigDecimal.ZERO);
                });
    }

    private <T> T executeWithExecutor(Function<ExecutorService, T> work) {
        ExecutorService configured = executorServiceOverride != null
                ? executorServiceOverride
                : managedExecutorService;
        if (configured != null) {
            return work.apply(configured);
        }
        ExecutorService fallback = Executors.newVirtualThreadPerTaskExecutor();
        try {
            return work.apply(fallback);
        } finally {
            fallback.shutdownNow();
        }
    }

    private static void cancelPending(List<? extends Future<?>> futures) {
        for (Future<?> future : futures) {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private YearMonth currentYearMonth() {
        return YearMonth.now(clock.withZone(ZoneOffset.UTC));
    }

    /**
     * Combined result for the Organization Credit Pool Overview page.
     *
     * @param overview         aggregated organization credit pool overview
     * @param dailyUsageReport day-by-day organization-wide AI credit usage report,
     *                         or {@code null} when only the chart fetch failed
     * @param chartErrorDetail safe user-facing detail when the chart fetch failed,
     *                         or {@code null} when daily usage succeeded
     */
    public record OrgCreditPoolPageData(
            OrgCreditPoolOverview overview,
            MonthlyUsageReport dailyUsageReport,
            String chartErrorDetail) {

        /**
         * Convenience constructor for successful overview and daily-usage fetches.
         *
         * @param overview         aggregated organization credit pool overview
         * @param dailyUsageReport day-by-day organization-wide AI credit usage report
         */
        public OrgCreditPoolPageData(
                OrgCreditPoolOverview overview,
                MonthlyUsageReport dailyUsageReport) {
            this(overview, dailyUsageReport, null);
        }

        /**
         * Returns {@code true} when daily usage chart data could not be loaded.
         *
         * @return {@code true} if {@code dailyUsageReport} is unavailable
         */
        public boolean isChartUnavailable() {
            return dailyUsageReport == null;
        }
    }

    /**
     * Fetches the organization credit pool overview and day-by-day org-wide usage in parallel
     * on the coordinator executor.
     *
     * <p>For the current UTC month, billing info and plan type are validated before fanning out
     * parallel requests so an invalid or unavailable subscription never triggers wasted
     * daily-usage API calls. For past months, billing validation and seat lookups are skipped
     * entirely. If the overview fails, the sibling daily-usage task is cancelled immediately and
     * the overview error is rethrown. If the overview succeeds and only the daily-usage (chart)
     * fetch fails with a non-fatal exception, the overview is preserved and returned with
     * {@code dailyUsageReport == null} and a safe {@code chartErrorDetail}. Errors and
     * cancellations are always propagated.</p>
     *
     * @param yearMonth    target year-month
     * @param forceRefresh whether to bypass the cache for a past month and refresh from the API
     * @return non-null {@link OrgCreditPoolPageData}
     * @throws ValidationException if the yearMonth input fails validation
     * @throws GitHubApiException  if billing validation or the overview API call fails
     */
    public OrgCreditPoolPageData getOrgCreditPoolPageData(YearMonth yearMonth, boolean forceRefresh) {
        YearMonth currentMonth = currentYearMonth();
        YearMonth ym = validateYearMonth(yearMonth, currentMonth);
        String orgValue = validateOrg(org);
        boolean isCurrentMonthForRouting = ym.equals(currentMonth);

        LOG.infof("Org credit pool page query started: org=%s, yearMonth=%s, forceRefresh=%s",
                orgValue, ym, forceRefresh);
        long startNs = System.nanoTime();
        CopilotBillingInfo billingInfo = isCurrentMonthForRouting
                ? requireBillingInfo(orgValue, ym)
                : null;

        OrgCreditPoolPageData pageData = executeWithExecutor(executor -> {
            CompletionService<Object> completionService = new ExecutorCompletionService<>(executor);
            List<Future<Object>> futures = new ArrayList<>(2);
            Future<Object> overviewFuture = null;

            OrgCreditPoolOverview overview = null;
            MonthlyUsageReport dailyUsage = null;
            Throwable dailyUsageFailure = null;
            boolean completedNormally = false;
            try {
                overviewFuture = completionService.submit(() ->
                        fetchOrgCreditPoolOverview(
                                orgValue, ym, isCurrentMonthForRouting, forceRefresh, billingInfo, startNs));
                futures.add(overviewFuture);
                futures.add(completionService.submit(() ->
                        fetchOrgDailyUsage(orgValue, ym, isCurrentMonthForRouting, forceRefresh)));

                for (int completed = 0; completed < futures.size(); completed++) {
                    Future<Object> finished = completionService.take();
                    if (finished == overviewFuture) {
                        overview = (OrgCreditPoolOverview) finished.get();
                    } else {
                        try {
                            dailyUsage = (MonthlyUsageReport) finished.get();
                        } catch (ExecutionException ex) {
                            Throwable cause = GitHubApiUsageRepository.unwrapCause(ex);
                            if (cause instanceof Error error) {
                                throw error;
                            }
                            if (cause instanceof CancellationException ce) {
                                throw ce;
                            }
                            dailyUsageFailure = cause;
                        }
                    }
                }
                completedNormally = true;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Org credit pool page query was interrupted");
            } catch (ExecutionException ex) {
                GitHubApiUsageRepository.rethrowUnwrapped(
                        ex, "Unexpected error while fetching org credit pool data");
            } finally {
                if (!completedNormally) {
                    cancelPending(futures);
                }
            }

            // Re-check after both tasks complete so a UTC rollover while waiting on
            // daily usage never exposes current-month capacity for a now-historical month.
            if (overview.isPoolCapacityAvailable() && !ym.equals(currentYearMonth())) {
                overview = new OrgCreditPoolOverview(
                        overview.getOrg(),
                        overview.getYearMonth(),
                        overview.getTotalGrossQuantity(),
                        overview.getTotalDiscountQuantity(),
                        overview.getTotalNetQuantity(),
                        overview.getTotalNetAmount(),
                        null,
                        overview.getAdditionalBudgetCredits(),
                        overview.isPreventFurtherUsage(),
                        overview.getFetchedAt(),
                        overview.getDataSource());
            }

            if (dailyUsageFailure != null) {
                if (dailyUsageFailure instanceof GitHubApiException apiEx) {
                    LOG.warnf("Org daily usage chart fetch failed while preserving overview: "
                                    + "org=%s, yearMonth=%s, HTTP %d: %s",
                            orgValue, ym, apiEx.getHttpStatus(), apiEx.getSummary());
                    return new OrgCreditPoolPageData(overview, null,
                            "GitHub API Error (HTTP %d): %s".formatted(
                                    apiEx.getHttpStatus(), apiEx.getSummary()));
                }
                LOG.warnf(dailyUsageFailure,
                        "Unexpected error fetching org daily usage chart while preserving overview: "
                                + "org=%s, yearMonth=%s",
                        orgValue, ym);
                return new OrgCreditPoolPageData(overview, null,
                        "An unexpected error occurred while loading daily usage data.");
            }

            return new OrgCreditPoolPageData(overview, dailyUsage, null);
        });

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        LOG.infof("Org credit pool page query completed: org=%s, yearMonth=%s, "
                        + "activeDays=%s, elapsedMs=%d",
                orgValue, ym,
                pageData.dailyUsageReport() != null
                        ? pageData.dailyUsageReport().getDailyUsages().size()
                        : "unavailable",
                elapsedMs);
        return pageData;
    }

    /**
     * Fetches organization-wide AI credit usage, budget settings, and billing information,
     * then computes pool capacity only for the current UTC month.
     *
     * <p>When {@code forceRefresh} is {@code true} for a past month, usage and budget
     * data are fetched directly from the GitHub API and the cached database entry is
     * overwritten. Current-month lookups always query the GitHub API and are never persisted.</p>
     *
     * @param yearMonth    target year-month
     * @param forceRefresh whether to bypass the cache for a past month and refresh from the API
     * @return non-null {@link OrgCreditPoolOverview}
     * @throws ValidationException  if the yearMonth input fails validation
     * @throws GitHubApiException   if any upstream API call fails after all retries
     */
    public OrgCreditPoolOverview getOrgCreditPoolOverview(YearMonth yearMonth, boolean forceRefresh) {
        YearMonth currentMonth = currentYearMonth();
        YearMonth ym = validateYearMonth(yearMonth, currentMonth);
        String orgValue = validateOrg(org);
        boolean isCurrentMonthForRouting = ym.equals(currentMonth);

        LOG.infof("Org credit pool query started: org=%s, yearMonth=%s, forceRefresh=%s",
                orgValue, ym, forceRefresh);
        long startNs = System.nanoTime();
        CopilotBillingInfo billingInfo = isCurrentMonthForRouting
                ? requireBillingInfo(orgValue, ym)
                : null;
        return fetchOrgCreditPoolOverview(
                orgValue, ym, isCurrentMonthForRouting, forceRefresh, billingInfo, startNs);
    }

    private OrgCreditPoolOverview fetchOrgCreditPoolOverview(String orgValue,
                                                             YearMonth ym,
                                                             boolean isCurrentMonthForRouting,
                                                             boolean forceRefresh,
                                                             CopilotBillingInfo billingInfo,
                                                             long startNs) {
        BigDecimal poolCapacity = null;
        // Recheck UTC month after billing and seat calls so a midnight rollover never
        // turns current seat assignments into historical pool capacity.
        if (billingInfo != null && ym.equals(currentYearMonth())) {
            List<LocalDate> seatAssignmentDates =
                    apiRepository.findCopilotSeatAssignmentDates(orgValue);
            if (ym.equals(currentYearMonth())) {
                poolCapacity = seatAssignmentDates.stream()
                        .map(date -> PoolCapacityCalculator.calculateSeatCredits(
                                billingInfo.getPlanType(), date, ym))
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
            }
        }

        OrgCreditPoolOverview rawOverview;
        if (!isCurrentMonthForRouting && forceRefresh) {
            rawOverview = databaseRepository.save(apiRepository.findOrgCreditPoolUsage(orgValue, ym));
        } else {
            UsageRepository repository = selectRepository(isCurrentMonthForRouting);
            rawOverview = repository.findOrgCreditPoolUsage(orgValue, ym);
        }

        // Re-check after seat lookup and usage fetch so any UTC month rollover leaves
        // historical pool capacity (and derived metrics) unavailable.
        if (poolCapacity != null && !ym.equals(currentYearMonth())) {
            poolCapacity = null;
        }

        OrgCreditPoolOverview overview = new OrgCreditPoolOverview(
                rawOverview.getOrg(),
                rawOverview.getYearMonth(),
                rawOverview.getTotalGrossQuantity(),
                rawOverview.getTotalDiscountQuantity(),
                rawOverview.getTotalNetQuantity(),
                rawOverview.getTotalNetAmount(),
                poolCapacity,
                rawOverview.getAdditionalBudgetCredits(),
                rawOverview.isPreventFurtherUsage(),
                rawOverview.getFetchedAt(),
                rawOverview.getDataSource());

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        boolean capacityAvailable = overview.isPoolCapacityAvailable();
        LOG.infof("Org credit pool query completed: org=%s, yearMonth=%s, source=%s, "
                        + "poolCapacity=%s, remaining=%s, usageRate=%s, elapsedMs=%d",
                orgValue, ym,
                overview.getDataSource(),
                capacityAvailable ? overview.getTotalPoolCapacity() : "unavailable",
                capacityAvailable ? overview.getRemainingPool() : "unavailable",
                capacityAvailable ? overview.getUsageRatePercent() + "%" : "unavailable",
                elapsedMs);

        return overview;
    }

    /**
     * Fetches day-by-day org-wide AI credit usage for the requested month.
     *
     * <p>When {@code forceRefresh} is {@code true} for a past month, the GitHub API
     * is queried directly and the cached database entry is overwritten. Current-month
     * lookups always query the GitHub API and are never persisted.</p>
     *
     * @param yearMonth    target year-month
     * @param forceRefresh whether to bypass the cache for a past month and refresh from the API
     * @return non-null {@link MonthlyUsageReport}
     * @throws ValidationException  if the yearMonth input fails validation
     * @throws GitHubApiException   if the upstream API call fails after all retries
     */
    public MonthlyUsageReport getOrgDailyUsage(YearMonth yearMonth, boolean forceRefresh) {
        YearMonth currentMonth = currentYearMonth();
        YearMonth ym = validateYearMonth(yearMonth, currentMonth);
        String orgValue = validateOrg(org);
        return fetchOrgDailyUsage(orgValue, ym, ym.equals(currentMonth), forceRefresh);
    }

    private MonthlyUsageReport fetchOrgDailyUsage(String orgValue,
                                                  YearMonth ym,
                                                  boolean isCurrentMonthForRouting,
                                                  boolean forceRefresh) {
        LOG.infof("Org daily usage query started: org=%s, yearMonth=%s, forceRefresh=%s",
                orgValue, ym, forceRefresh);
        long startNs = System.nanoTime();

        MonthlyUsageReport report;
        if (!isCurrentMonthForRouting && forceRefresh) {
            report = databaseRepository.saveOrgDailyUsage(apiRepository.findOrgDailyUsage(orgValue, ym));
        } else {
            UsageRepository repository = selectRepository(isCurrentMonthForRouting);
            report = repository.findOrgDailyUsage(orgValue, ym);
        }

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        LOG.infof("Org daily usage query completed: org=%s, yearMonth=%s, source=%s, "
                        + "activeDays=%d, totalGrossQuantity=%.4f, elapsedMs=%d",
                orgValue, ym, report.getDataSource(),
                report.getDailyUsages().size(), report.getTotalGrossQuantity(), elapsedMs);

        return report;
    }

    // -------------------------------------------------------------------------
    // Validation
    // -------------------------------------------------------------------------

    private CopilotBillingInfo requireBillingInfo(String orgValue, YearMonth ym) {
        CopilotBillingInfo billingInfo = apiRepository.findCopilotBillingInfo(orgValue)
                .orElseThrow(() -> new GitHubApiException(404,
                        "Copilot billing information is unavailable for org: " + orgValue, null));
        validatePlanType(billingInfo, ym);
        return billingInfo;
    }

    private static void validatePlanType(CopilotBillingInfo billingInfo, YearMonth ym) {
        try {
            PoolCapacityCalculator.calculatePoolCapacity(billingInfo.getPlanType(), 0, ym);
        } catch (IllegalArgumentException ex) {
            throw new GitHubApiException(422,
                    "Unrecognized Copilot plan type returned by GitHub API: '"
                            + billingInfo.getPlanType() + "'", ex);
        }
    }

    static String validateOrg(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ValidationException("GitHub organization must not be empty.");
        }
        return raw.trim();
    }

    static String validateLogin(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ValidationException("GitHub login must not be empty.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > LOGIN_MAX_LENGTH) {
            throw new ValidationException(
                    "GitHub login must not exceed %d characters.".formatted(LOGIN_MAX_LENGTH));
        }
        return trimmed;
    }

    static YearMonth validateYearMonth(String raw) {
        return validateYearMonth(raw, YearMonth.now(ZoneOffset.UTC));
    }

    static YearMonth validateYearMonth(String raw, YearMonth currentMonth) {
        if (raw == null || raw.isBlank()) {
            throw new ValidationException("Year-month must not be empty.");
        }
        YearMonth ym;
        try {
            ym = YearMonth.parse(raw.trim(), YEAR_MONTH_FMT);
        } catch (DateTimeParseException e) {
            throw new ValidationException(
                    "Year-month must be in YYYY-MM format (e.g. 2025-06).");
        }
        if (ym.isAfter(currentMonth)) {
            throw new ValidationException(
                    "Future months are not allowed. "
                    + "Please enter a month up to %s (current UTC month).".formatted(currentMonth));
        }
        return ym;
    }

    static YearMonth validateYearMonth(YearMonth ym) {
        return validateYearMonth(ym, YearMonth.now(ZoneOffset.UTC));
    }

    static YearMonth validateYearMonth(YearMonth ym, YearMonth currentMonth) {
        if (ym == null) {
            throw new ValidationException("Year-month must not be empty.");
        }
        if (ym.isAfter(currentMonth)) {
            throw new ValidationException(
                    "Future months are not allowed. "
                    + "Please enter a month up to %s (current UTC month).".formatted(currentMonth));
        }
        return ym;
    }

    // -------------------------------------------------------------------------
    // Repository selection
    // -------------------------------------------------------------------------

    /**
     * Returns the {@link UsageRepository} appropriate for the requested month.
     *
     * <p>Past months use {@link DatabaseUsageRepository} (PostgreSQL read-through cache);
     * the current UTC month always uses {@link GitHubApiUsageRepository}.</p>
     */
    private UsageRepository selectRepository(boolean isCurrentMonth) {
        if (!isCurrentMonth) {
            return databaseRepository;
        }
        return apiRepository;
    }
}
