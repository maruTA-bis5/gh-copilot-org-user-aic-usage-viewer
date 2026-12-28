package io.github.marutabis5.copilotviewer.service;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.repository.UsageRepository;
import io.github.marutabis5.copilotviewer.infrastructure.database.DatabaseUsageRepository;
import io.github.marutabis5.copilotviewer.infrastructure.github.GitHubApiUsageRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;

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
        return findUsage(loginRaw, yearMonthRaw, false);
    }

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
        YearMonth ym    = validateYearMonth(yearMonthRaw);
        String orgValue = validateOrg(org);
        LOG.infof("Usage query started: org=%s, user=%s, yearMonth=%s, forceRefresh=%s",
                orgValue, login, ym, forceRefresh);
        long startNs = System.nanoTime();

        MonthlyUsageReport report;
        boolean isCurrentMonthForRouting = ym.equals(currentUtcMonth());
        if (!isCurrentMonthForRouting && forceRefresh) {
            report = databaseRepository.save(apiRepository.findByOrgAndUserAndMonth(orgValue, login, ym));
        } else {
            UsageRepository repository = selectRepository(isCurrentMonthForRouting);
            report = repository.findByOrgAndUserAndMonth(orgValue, login, ym);
        }

        // Re-check after usage fetch so a UTC month rollover does not attach
        // current-month seat included credits to a now-historical report.
        if (ym.equals(currentUtcMonth())) {
            Optional<BigDecimal> includedCredits = apiRepository.findCopilotBillingInfo(orgValue)
                    .map(billingInfo -> {
                        validatePlanType(billingInfo, ym);
                        return apiRepository.findCopilotSeatAssignmentDate(orgValue, login)
                                .map(date -> PoolCapacityCalculator.calculateSeatCredits(
                                        billingInfo.getPlanType(), date, ym))
                                .orElse(BigDecimal.ZERO);
                    });
            // Re-check after seat/billing calls complete in case the month rolled over in flight.
            if (ym.equals(currentUtcMonth())) {
                if (includedCredits.isEmpty()) {
                    LOG.warnf("Copilot billing information is unavailable; "
                                    + "seat included credits cannot be determined: org=%s, user=%s, yearMonth=%s",
                            orgValue, login, ym);
                }
                report = new MonthlyUsageReport(report.getOrg(), report.getLogin(), report.getYearMonth(),
                        report.getDailyUsages(), report.getFetchedAt(),
                        includedCredits.orElse(null), includedCredits.isEmpty(),
                        report.getUserBudgetCapacityCredits(),
                        report.getUserBudgetConsumedCredits(),
                        report.isUniversalBudget(),
                        report.isUserBudgetLookupUnavailable(),
                        report.isPreventFurtherUserBudgetUsage(),
                        report.getDataSource());
            }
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
        return getOrgCreditPoolOverview(yearMonth, false);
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
        YearMonth ym    = validateYearMonth(yearMonth);
        String orgValue = validateOrg(org);

        LOG.infof("Org credit pool query started: org=%s, yearMonth=%s, forceRefresh=%s",
                orgValue, ym, forceRefresh);
        long startNs = System.nanoTime();

        BigDecimal poolCapacity = null;
        if (ym.equals(currentUtcMonth())) {
            CopilotBillingInfo billingInfo = requireBillingInfo(orgValue, ym);
            // Re-check after billing lookup so a UTC month rollover leaves historical capacity unavailable.
            if (ym.equals(currentUtcMonth())) {
                poolCapacity = apiRepository.findCopilotSeatAssignmentDates(orgValue).stream()
                        .map(date -> PoolCapacityCalculator.calculateSeatCredits(
                                billingInfo.getPlanType(), date, ym))
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
            }
        }

        OrgCreditPoolOverview rawOverview;
        boolean isCurrentMonthForRouting = ym.equals(currentUtcMonth());
        if (!isCurrentMonthForRouting && forceRefresh) {
            rawOverview = databaseRepository.save(apiRepository.findOrgCreditPoolUsage(orgValue, ym));
        } else {
            UsageRepository repository = selectRepository(isCurrentMonthForRouting);
            rawOverview = repository.findOrgCreditPoolUsage(orgValue, ym);
        }

        // Re-check after seat lookup and usage fetch so any UTC month rollover leaves
        // historical pool capacity (and derived metrics) unavailable.
        if (poolCapacity != null && !ym.equals(currentUtcMonth())) {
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
        YearMonth currentMonth = YearMonth.now(ZoneOffset.UTC);
        if (ym.isAfter(currentMonth)) {
            throw new ValidationException(
                    "Future months are not allowed. "
                    + "Please enter a month up to %s (current UTC month).".formatted(currentMonth));
        }
        return ym;
    }

    static YearMonth validateYearMonth(YearMonth ym) {
        if (ym == null) {
            throw new ValidationException("Year-month must not be empty.");
        }
        YearMonth currentMonth = YearMonth.now(ZoneOffset.UTC);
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

    YearMonth currentUtcMonth() {
        return YearMonth.now(ZoneOffset.UTC);
    }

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
