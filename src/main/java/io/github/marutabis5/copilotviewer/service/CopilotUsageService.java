package io.github.marutabis5.copilotviewer.service;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.repository.UsageRepository;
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
 * <h2>Repository selection (future extension)</h2>
 * <ul>
 *   <li>Current month (UTC) → {@link GitHubApiUsageRepository} (real-time)</li>
 *   <li>Past month → {@link GitHubApiUsageRepository} for MVP;
 *       will be replaced by {@code SqliteUsageRepository} (read-through cache)
 *       in a future sprint</li>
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
     * @param loginRaw     raw login string entered by the user (trimmed internally)
     * @param yearMonthRaw raw year-month string in {@code YYYY-MM} format
     * @return non-null {@link MonthlyUsageReport} (may be empty if no usage was recorded)
     * @throws ValidationException  if any input fails validation
     * @throws GitHubApiException   if the upstream API call fails after all retries
     */
    public MonthlyUsageReport findUsage(String loginRaw, String yearMonthRaw) {
        String login    = validateLogin(loginRaw);
        YearMonth currentMonth = currentYearMonth();
        YearMonth ym    = validateYearMonth(yearMonthRaw, currentMonth);
        String orgValue = validateOrg(org);

        UsageRepository repository = selectRepository(ym);

        LOG.infof("Usage query started: org=%s, user=%s, yearMonth=%s",
                orgValue, login, ym);
        long startNs = System.nanoTime();

        MonthlyUsageReport report = ym.equals(currentMonth)
                ? findCurrentMonthUsageParallel(repository, orgValue, login, ym)
                : repository.findByOrgAndUserAndMonth(orgValue, login, ym);

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        LOG.infof("Usage query completed: org=%s, user=%s, yearMonth=%s, "
                        + "activeDays=%d, totalGrossQuantity=%.4f, elapsedMs=%d",
                orgValue, login, ym,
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
                        null, false,
                        usageReport.getUserBudgetCapacityCredits(),
                        usageReport.getUserBudgetConsumedCredits(),
                        usageReport.isUniversalBudget(),
                        usageReport.isUserBudgetLookupUnavailable(),
                        usageReport.isPreventFurtherUserBudgetUsage());
            }
            if (includedCredits.isEmpty()) {
                LOG.warnf("Copilot billing information is unavailable; "
                                + "seat included credits cannot be determined: org=%s, user=%s, yearMonth=%s",
                        orgValue, login, ym);
            }
            return new MonthlyUsageReport(usageReport.getOrg(), usageReport.getLogin(), usageReport.getYearMonth(),
                    usageReport.getDailyUsages(), usageReport.getFetchedAt(),
                    includedCredits.orElse(null), includedCredits.isEmpty(),
                    usageReport.getUserBudgetCapacityCredits(),
                    usageReport.getUserBudgetConsumedCredits(),
                    usageReport.isUniversalBudget(),
                    usageReport.isUserBudgetLookupUnavailable(),
                    usageReport.isPreventFurtherUserBudgetUsage());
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
     * @param dailyUsageReport day-by-day organization-wide AI credit usage report
     */
    public record OrgCreditPoolPageData(
            OrgCreditPoolOverview overview,
            MonthlyUsageReport dailyUsageReport) {
    }

    /**
     * Fetches the organization credit pool overview and day-by-day org-wide usage in parallel
     * on the coordinator executor, cancelling the sibling task on failure or interruption.
     *
     * @param yearMonth target year-month
     * @return non-null {@link OrgCreditPoolPageData}
     * @throws ValidationException if the yearMonth input fails validation
     * @throws GitHubApiException  if any upstream API call fails after all retries
     */
    public OrgCreditPoolPageData getOrgCreditPoolPageData(YearMonth yearMonth) {
        YearMonth currentMonth = currentYearMonth();
        YearMonth ym = validateYearMonth(yearMonth, currentMonth);
        String orgValue = validateOrg(org);
        UsageRepository repository = selectRepository(ym);

        LOG.infof("Org credit pool page query started: org=%s, yearMonth=%s", orgValue, ym);
        long startNs = System.nanoTime();

        OrgCreditPoolPageData pageData = executeWithExecutor(executor -> {
            CompletionService<Object> completionService = new ExecutorCompletionService<>(executor);
            List<Future<Object>> futures = new ArrayList<>(2);
            OrgCreditPoolOverview overview = null;
            MonthlyUsageReport dailyUsage = null;
            boolean completedNormally = false;
            try {
                futures.add(completionService.submit(() ->
                        fetchOrgCreditPoolOverview(orgValue, ym, currentMonth)));
                futures.add(completionService.submit(() ->
                        fetchOrgDailyUsage(repository, orgValue, ym)));

                for (int completed = 0; completed < futures.size(); completed++) {
                    Future<Object> finished = completionService.take();
                    Object value = finished.get();
                    if (value instanceof OrgCreditPoolOverview o) {
                        overview = o;
                    } else {
                        dailyUsage = (MonthlyUsageReport) value;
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

            return new OrgCreditPoolPageData(overview, dailyUsage);
        });

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        LOG.infof("Org credit pool page query completed: org=%s, yearMonth=%s, "
                        + "activeDays=%d, elapsedMs=%d",
                orgValue, ym, pageData.dailyUsageReport().getDailyUsages().size(), elapsedMs);
        return pageData;
    }

    /**
     * Fetches organization-wide AI credit usage, budget settings, and billing information,
     * then computes pool capacity only for the current UTC month.
     *
     * @param yearMonth target year-month
     * @return non-null {@link OrgCreditPoolOverview}
     * @throws ValidationException  if the yearMonth input fails validation
     * @throws GitHubApiException   if any upstream API call fails after all retries
     */
    public OrgCreditPoolOverview getOrgCreditPoolOverview(YearMonth yearMonth) {
        YearMonth currentMonth = currentYearMonth();
        YearMonth ym = validateYearMonth(yearMonth, currentMonth);
        String orgValue = validateOrg(org);
        return fetchOrgCreditPoolOverview(orgValue, ym, currentMonth);
    }

    private OrgCreditPoolOverview fetchOrgCreditPoolOverview(
            String orgValue, YearMonth ym, YearMonth currentMonth) {
        LOG.infof("Org credit pool query started: org=%s, yearMonth=%s", orgValue, ym);
        long startNs = System.nanoTime();

        CopilotBillingInfo billingInfo = requireBillingInfo(orgValue, ym);
        BigDecimal poolCapacity = null;
        if (ym.equals(currentMonth)) {
            poolCapacity = apiRepository.findCopilotSeatAssignmentDates(orgValue).stream()
                    .map(date -> PoolCapacityCalculator.calculateSeatCredits(
                            billingInfo.getPlanType(), date, ym))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        OrgCreditPoolOverview rawOverview = apiRepository.findOrgCreditPoolUsage(orgValue, ym);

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
                rawOverview.getFetchedAt());

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        boolean capacityAvailable = overview.isPoolCapacityAvailable();
        LOG.infof("Org credit pool query completed: org=%s, yearMonth=%s, "
                        + "poolCapacity=%s, remaining=%s, usageRate=%s, elapsedMs=%d",
                orgValue, ym,
                capacityAvailable ? overview.getTotalPoolCapacity() : "unavailable",
                capacityAvailable ? overview.getRemainingPool() : "unavailable",
                capacityAvailable ? overview.getUsageRatePercent() + "%" : "unavailable",
                elapsedMs);

        return overview;
    }

    /**
     * Fetches day-by-day org-wide AI credit usage for the requested month.
     *
     * @param yearMonth target year-month
     * @return non-null {@link MonthlyUsageReport}
     * @throws ValidationException  if the yearMonth input fails validation
     * @throws GitHubApiException   if the upstream API call fails after all retries
     */
    public MonthlyUsageReport getOrgDailyUsage(YearMonth yearMonth) {
        YearMonth ym = validateYearMonth(yearMonth, currentYearMonth());
        String orgValue = validateOrg(org);
        UsageRepository repository = selectRepository(ym);
        return fetchOrgDailyUsage(repository, orgValue, ym);
    }

    private MonthlyUsageReport fetchOrgDailyUsage(
            UsageRepository repository, String orgValue, YearMonth ym) {
        LOG.infof("Org daily usage query started: org=%s, yearMonth=%s", orgValue, ym);
        long startNs = System.nanoTime();

        MonthlyUsageReport report = repository.findOrgDailyUsage(orgValue, ym);

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        LOG.infof("Org daily usage query completed: org=%s, yearMonth=%s, activeDays=%d, totalGrossQuantity=%.4f, elapsedMs=%d",
                orgValue, ym, report.getDailyUsages().size(), report.getTotalGrossQuantity(), elapsedMs);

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
     * <p>In the MVP, the GitHub API repository is always used. When the
     * SQLite read-through cache is implemented, past months will be routed to
     * {@code SqliteUsageRepository} instead.</p>
     */
    private UsageRepository selectRepository(YearMonth yearMonth) {
        // MVP: always use the real-time GitHub API.
        // Future: if (!yearMonth.equals(YearMonth.now(ZoneOffset.UTC))) return sqliteRepository;
        return apiRepository;
    }
}
