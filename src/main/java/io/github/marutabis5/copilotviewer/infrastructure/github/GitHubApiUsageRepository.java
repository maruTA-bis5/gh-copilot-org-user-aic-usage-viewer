package io.github.marutabis5.copilotviewer.infrastructure.github;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import io.github.marutabis5.copilotviewer.domain.repository.UsageRepository;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.AiCreditUsageResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.BudgetDto;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.BudgetsResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotBillingResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotSeatDto;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotSeatsResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.UsageItemDto;
import io.github.marutabis5.copilotviewer.service.GitHubApiException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.faulttolerance.Retry;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * {@link UsageRepository} implementation that fetches data in real time from
 * {@code GET /organizations/{org}/settings/billing/ai_credit/usage}.
 *
 * <p>Because the API does not support a date range in a single call, one
 * request is made per calendar day in the requested month.
 * Each request is retried up to <em>2</em> times with a 1-second delay
 * on HTTP 429 or 5xx responses using MicroProfile Fault Tolerance {@link Retry}.</p>
 */
@ApplicationScoped
public class GitHubApiUsageRepository implements UsageRepository {

    private static final Logger LOG = Logger.getLogger(GitHubApiUsageRepository.class);
    private static final String ORGANIZATION_SCOPE = "organization";
    private static final String USER_SCOPE = "user";
    private static final String MULTI_USER_CUSTOMER_SCOPE = "multi_user_customer";
    private static final String BUNDLE_PRICING = "BundlePricing";
    private static final String AI_CREDITS = "ai_credits";
    private static final BigDecimal AI_CREDITS_PER_USD = BigDecimal.valueOf(100);

    /** Statuses that warrant a retry (delegated to {@link Retry} via rethrowing). */
    private static boolean isRetryable(int status) {
        return status == 429 || (status >= 500 && status <= 599);
    }

    @Inject
    @RestClient
    GitHubBillingClient billingClient;

    /** Self-reference via CDI proxy so that {@link Retry} interceptors are applied. */
    @Inject
    GitHubApiUsageRepository self;

    @Override
    public MonthlyUsageReport findByOrgAndUserAndMonth(String org,
                                                       String login,
                                                       YearMonth yearMonth) {
        Instant fetchedAt = Instant.now();
        LocalDate firstDay = yearMonth.atDay(1);
        LocalDate lastDay  = yearMonth.atEndOfMonth();

        List<DailyUsage> dailyUsages = new ArrayList<>();

        for (LocalDate date = firstDay; !date.isAfter(lastDay); date = date.plusDays(1)) {
            AiCreditUsageResponse response;
            try {
                response = self.fetchDayWithRetry(
                        org, login, date.getYear(), date.getMonthValue(), date.getDayOfMonth());
            } catch (WebApplicationException ex) {
                // Retries exhausted – convert to a safe exception with no token exposure.
                int status = ex.getResponse().getStatus();
                String summary = buildSafeSummary(status);
                LOG.errorf("GitHub API failed for %s/%s %s after retries. HTTP %d: %s",
                        org, login, date, status, summary);
                throw new GitHubApiException(status, summary, ex);
            }

            List<UsageItem> items = mapItems(response);
            if (!items.isEmpty()) {
                dailyUsages.add(new DailyUsage(date, items));
            }
        }

        BigDecimal userBudgetCapacityCredits = null;
        BigDecimal userBudgetConsumedCredits = null;
        boolean universalBudget = false;
        boolean userBudgetLookupUnavailable = false;
        boolean preventFurtherUserBudgetUsage = false;
        if (yearMonth.equals(YearMonth.now(ZoneOffset.UTC))) {
            Optional<BudgetDto> applicableBudget;
            try {
                applicableBudget = findUserAiCreditsBudget(org, login);
                if (applicableBudget.isEmpty()) {
                    applicableBudget = findUniversalAiCreditsBudget(org, login);
                    universalBudget = applicableBudget.isPresent();
                }
            } catch (GitHubApiException ex) {
                LOG.warnf("GitHub API failed to retrieve user budgets for %s/%s. HTTP %d: %s",
                        org, login, ex.getHttpStatus(), ex.getSummary());
                applicableBudget = Optional.empty();
                userBudgetLookupUnavailable = true;
            } catch (WebApplicationException ex) {
                int status = ex.getResponse().getStatus();
                String summary = buildSafeSummary(status);
                LOG.warnf("GitHub API failed to retrieve user budgets for %s/%s after retries. HTTP %d: %s",
                        org, login, status, summary);
                applicableBudget = Optional.empty();
                userBudgetLookupUnavailable = true;
            } catch (ProcessingException ex) {
                // Budget lookup is optional; preserve the usage already fetched even if it fails.
                LOG.warnf("GitHub API failed to process user budget lookup for %s/%s", org, login);
                applicableBudget = Optional.empty();
                userBudgetLookupUnavailable = true;
            }
            userBudgetCapacityCredits = applicableBudget.map(BudgetDto::getBudgetAmount)
                    .map(GitHubApiUsageRepository::toAiCreditAmount)
                    .orElse(null);
            userBudgetConsumedCredits = applicableBudget.map(BudgetDto::getConsumedAmount)
                    .map(GitHubApiUsageRepository::toAiCreditAmount)
                    .orElse(null);
            preventFurtherUserBudgetUsage = applicableBudget
                    .map(BudgetDto::isPreventFurtherUsage)
                    .orElse(false);
        }
        return new MonthlyUsageReport(org, login, yearMonth, dailyUsages, fetchedAt,
                null, false, userBudgetCapacityCredits, userBudgetConsumedCredits,
                universalBudget, userBudgetLookupUnavailable, preventFurtherUserBudgetUsage,
                UsageDataSource.API);
    }

    @Override
    public OrgCreditPoolOverview findOrgCreditPoolUsage(String org, YearMonth yearMonth) {
        Instant fetchedAt = Instant.now();
        AiCreditUsageResponse response;
        try {
            response = self.fetchMonthWithRetry(
                    org, null, yearMonth.getYear(), yearMonth.getMonthValue());
        } catch (WebApplicationException ex) {
            int status = ex.getResponse().getStatus();
            String summary = buildSafeSummary(status);
            LOG.errorf("GitHub API failed for org-pool %s %s after retries. HTTP %d: %s",
                    org, yearMonth, status, summary);
            throw new GitHubApiException(status, summary, ex);
        }

        Optional<BudgetDto> orgBudget;
        try {
            orgBudget = findOrganizationAiCreditsBudget(org);
        } catch (WebApplicationException ex) {
            int status = ex.getResponse().getStatus();
            String summary = buildSafeSummary(status);
            LOG.errorf("GitHub API failed for org budgets %s after retries. HTTP %d: %s",
                    org, status, summary);
            throw new GitHubApiException(status, summary, ex);
        }

        BigDecimal totalGross    = BigDecimal.ZERO;
        BigDecimal totalDiscount = BigDecimal.ZERO;
        BigDecimal totalNet      = BigDecimal.ZERO;
        BigDecimal totalAmount   = BigDecimal.ZERO;

        for (UsageItemDto dto : response.getUsageItems()) {
            totalGross    = totalGross.add(BigDecimal.valueOf(dto.getGrossQuantity()));
            totalDiscount = totalDiscount.add(BigDecimal.valueOf(dto.getDiscountQuantity()));
            totalNet      = totalNet.add(BigDecimal.valueOf(dto.getNetQuantity()));
            totalAmount   = totalAmount.add(BigDecimal.valueOf(dto.getNetAmount()));
        }

        return new OrgCreditPoolOverview(org, yearMonth,
                totalGross, totalDiscount, totalNet, totalAmount,
                null, // Pool capacity is calculated separately by the service.
                orgBudget.map(BudgetDto::getBudgetAmount)
                        .map(GitHubApiUsageRepository::toAiCreditAmount)
                        .orElse(null),
                orgBudget.map(BudgetDto::isPreventFurtherUsage).orElse(false),
                fetchedAt,
                UsageDataSource.API);
    }

    @Override
    public Optional<CopilotBillingInfo> findCopilotBillingInfo(String org) {
        CopilotBillingResponse response;
        try {
            response = self.fetchCopilotBillingWithRetry(org);
        } catch (GitHubApiException ex) {
            // A 404 may indicate missing or inaccessible billing information.
            if (ex.getHttpStatus() == 404) {
                return Optional.empty();
            }
            // Other errors were already logged in executeWithRetryHandling
            throw ex;
        } catch (WebApplicationException ex) {
            // Should not happen after executeWithRetryHandling changes, but handle defensively
            int status = ex.getResponse().getStatus();
            String summary = buildSafeSummary(status);
            LOG.errorf("GitHub API failed for copilot billing %s after retries. HTTP %d: %s",
                    org, status, summary);
            throw new GitHubApiException(status, summary, ex);
        }

        if (response == null) {
            return Optional.empty();
        }
        int totalSeats = response.getSeatBreakdown() != null
                ? response.getSeatBreakdown().getTotal()
                : 0;
        String planType = response.getPlanType() != null ? response.getPlanType() : "";
        return Optional.of(new CopilotBillingInfo(totalSeats, planType));
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    public List<LocalDate> findCopilotSeatAssignmentDates(String org) {
        List<LocalDate> dates = new ArrayList<>();
        for (int page = 1; ; page++) {
            int currentPage = page;
            CopilotSeatsResponse response = handleExhaustedRetries(
                    () -> self.fetchCopilotSeatsWithRetry(org, currentPage),
                    "copilot seats %s page %d".formatted(org, page));
            response.getSeats().stream().map(GitHubApiUsageRepository::assignmentDate)
                    .forEach(dates::add);
            if (response.getSeats().size() < 100) {
                return List.copyOf(dates);
            }
        }
    }

    public Optional<LocalDate> findCopilotSeatAssignmentDate(String org, String login) {
        try {
            return Optional.of(assignmentDate(handleExhaustedRetries(
                    () -> self.fetchCopilotSeatWithRetry(org, login),
                    "copilot seat %s/%s".formatted(org, login))));
        } catch (GitHubApiException ex) {
            if (ex.getHttpStatus() == 404) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    private static LocalDate assignmentDate(CopilotSeatDto seat) {
        if (seat.getCreatedAt() == null) {
            LOG.error("GitHub Copilot seat response is missing created_at");
            throw new GitHubApiException(502, "Copilot seat assignment date is unavailable.");
        }
        try {
            return OffsetDateTime.parse(seat.getCreatedAt())
                    .atZoneSameInstant(ZoneOffset.UTC).toLocalDate();
        } catch (DateTimeParseException ex) {
            LOG.error("GitHub Copilot seat response contains an invalid created_at");
            throw new GitHubApiException(502, "Copilot seat assignment date is invalid.", ex);
        }
    }

    private <T> T handleExhaustedRetries(Supplier<T> action, String context) {
        try {
            return action.get();
        } catch (WebApplicationException ex) {
            int status = ex.getResponse().getStatus();
            String summary = buildSafeSummary(status);
            LOG.errorf("GitHub API failed for %s after retries. HTTP %d: %s",
                    context, status, summary);
            throw new GitHubApiException(status, summary, ex);
        }
    }

    @Retry(maxRetries = 2, delay = 1_000, delayUnit = ChronoUnit.MILLIS,
           retryOn = WebApplicationException.class, jitter = 0)
    CopilotSeatsResponse fetchCopilotSeatsWithRetry(String org, int page) {
        return executeWithRetryHandling(
                () -> billingClient.getCopilotSeats(org, 100, page),
                "copilot seats %s page %d".formatted(org, page));
    }

    @Retry(maxRetries = 2, delay = 1_000, delayUnit = ChronoUnit.MILLIS,
           retryOn = WebApplicationException.class, jitter = 0)
    CopilotSeatDto fetchCopilotSeatWithRetry(String org, String login) {
        return executeWithRetryHandling(
                () -> billingClient.getCopilotSeat(org, login),
                "copilot seat %s/%s".formatted(org, login));
    }

    /**
     * Calls the GitHub API for a single day.
     * Retryable failures (HTTP 429 / 5xx) rethrow the {@link WebApplicationException}
     * so that the MicroProfile Fault Tolerance {@link Retry} interceptor can retry.
     * Non-retryable failures (other 4xx) throw {@link GitHubApiException} directly,
     * which is not in {@code retryOn} and therefore aborts immediately.
     */
    @Retry(maxRetries = 2, delay = 1_000, delayUnit = ChronoUnit.MILLIS,
           retryOn = WebApplicationException.class, jitter = 0)
    AiCreditUsageResponse fetchDayWithRetry(String org, String login,
                                            int year, int month, int day) {
        return executeWithRetryHandling(
                () -> billingClient.getAiCreditUsage(org, year, month, day, login),
                "%s/%s %04d-%02d-%02d".formatted(org, login, year, month, day));
    }

    /**
     * Calls the GitHub API for the entire given month.
     * Retryable failures (HTTP 429 / 5xx) rethrow the {@link WebApplicationException}
     * so that the MicroProfile Fault Tolerance {@link Retry} interceptor can retry.
     * Non-retryable failures (other 4xx) throw {@link GitHubApiException} directly,
     * which is not in {@code retryOn} and therefore aborts immediately.
     */
    @Retry(maxRetries = 2, delay = 1_000, delayUnit = ChronoUnit.MILLIS,
           retryOn = WebApplicationException.class, jitter = 0)
    AiCreditUsageResponse fetchMonthWithRetry(String org, String login, int year, int month) {
        return executeWithRetryHandling(
                () -> billingClient.getAiCreditUsage(org, year, month, login),
                "%s/%s %04d-%02d".formatted(org, login, year, month));
    }

    @Retry(maxRetries = 2, delay = 1_000, delayUnit = ChronoUnit.MILLIS,
           retryOn = WebApplicationException.class, jitter = 0)
    CopilotBillingResponse fetchCopilotBillingWithRetry(String org) {
        return executeWithRetryHandling(
                () -> billingClient.getCopilotBilling(org),
                "copilot billing %s".formatted(org));
    }

    @Retry(maxRetries = 2, delay = 1_000, delayUnit = ChronoUnit.MILLIS,
           retryOn = WebApplicationException.class, jitter = 0)
    BudgetsResponse fetchBudgetsWithRetry(String org, int page, String scope, String user) {
        return executeWithRetryHandling(
                () -> billingClient.getBudgets(org, 100, page, scope, user),
                "budgets %s page %d".formatted(org, page));
    }

    private <T> T executeWithRetryHandling(Supplier<T> action, String context) {
        try {
            return action.get();
        } catch (WebApplicationException ex) {
            int status = ex.getResponse().getStatus();
            if (isRetryable(status)) {
                LOG.warnf("GitHub API HTTP %d for %s, will retry...", status, context);
                throw ex;
            }
            // For 404s, always throw GitHubApiException (non-retryable) instead of WebApplicationException.
            // This prevents wasteful retries since 404s won't become 200s on retry.
            String summary = buildSafeSummary(status);
            LOG.errorf("GitHub API non-retryable error for %s. HTTP %d: %s",
                    context, status, summary);
            throw new GitHubApiException(status, summary, ex);
        }
    }

    private static List<UsageItem> mapItems(AiCreditUsageResponse response) {
        return response.getUsageItems().stream()
                .map(dto -> new UsageItem(
                        nullToEmpty(dto.getProduct()),
                        nullToEmpty(dto.getSku()),
                        nullToEmpty(dto.getModel()),
                        nullToEmpty(dto.getUnitType()),
                        dto.getGrossQuantity(),
                        dto.getDiscountQuantity(),
                        dto.getNetQuantity(),
                        dto.getNetAmount()))
                .toList();
    }

    /**
     * Finds the first organization-wide AI credits budget, scanning subsequent pages as needed.
     *
     * @param org organization whose budgets are searched
     * @return the matching budget, or an empty optional after the final page
     */
    private Optional<BudgetDto> findOrganizationAiCreditsBudget(String org) {
        int page = 1;
        while (true) {
            BudgetsResponse response = self.fetchBudgetsWithRetry(org, page, null, null);
            Optional<BudgetDto> budget = response.getBudgets().stream()
                    .filter(dto -> ORGANIZATION_SCOPE.equalsIgnoreCase(dto.getBudgetScope()))
                    .filter(dto -> BUNDLE_PRICING.equalsIgnoreCase(dto.getBudgetType()))
                    .filter(dto -> AI_CREDITS.equalsIgnoreCase(dto.getBudgetProductSku()))
                    .findFirst();
            if (budget.isPresent() || !response.isHasNextPage()) {
                return budget;
            }
            page++;
        }
    }

    /**
     * Finds the user's AI credits budget, scanning subsequent pages as needed.
     *
     * @param org organization containing the budget
     * @param login user whose budget is searched
     * @return the matching budget, or an empty optional after the final page
     */
    private Optional<BudgetDto> findUserAiCreditsBudget(String org, String login) {
        return findAiCreditsBudget(org, login, USER_SCOPE);
    }

    private Optional<BudgetDto> findUniversalAiCreditsBudget(String org, String login) {
        return findAiCreditsBudget(org, login, MULTI_USER_CUSTOMER_SCOPE);
    }

    private Optional<BudgetDto> findAiCreditsBudget(String org, String login, String scope) {
        int page = 1;
        while (true) {
            BudgetsResponse response = self.fetchBudgetsWithRetry(org, page, scope, login);
            Optional<BudgetDto> budget = response.getBudgets().stream()
                    .filter(dto -> scope.equalsIgnoreCase(dto.getBudgetScope()))
                    .filter(dto -> USER_SCOPE.equals(scope)
                            ? login.equalsIgnoreCase(dto.getUser())
                            : MULTI_USER_CUSTOMER_SCOPE.equals(scope))
                    .filter(dto -> BUNDLE_PRICING.equalsIgnoreCase(dto.getBudgetType()))
                    .filter(dto -> AI_CREDITS.equalsIgnoreCase(dto.getBudgetProductSku()))
                    .findFirst();
            if (budget.isPresent()) {
                applyEffectiveBudgetConsumption(budget.get(), response.getEffectiveBudget());
                return budget;
            }
            if (!response.isHasNextPage()) {
                return budget;
            }
            page++;
        }
    }

    private static void applyEffectiveBudgetConsumption(BudgetDto budget, BudgetDto effectiveBudget) {
        if (effectiveBudget != null && effectiveBudget.getId() != null
                && effectiveBudget.getId().equals(budget.getId())) {
            if (effectiveBudget.getBudgetAmount() != null) {
                budget.setBudgetAmount(effectiveBudget.getBudgetAmount());
            }
            if (effectiveBudget.getConsumedAmount() != null) {
                budget.setConsumedAmount(effectiveBudget.getConsumedAmount());
            }
        }
    }

    /**
     * Converts the budget API's USD amount to AI credits.
     *
     * <p>The organization budget endpoint reports {@code budget_amount} in USD,
     * while the usage endpoint reports quantities in AI credits.</p>
     */
    private static BigDecimal toAiCreditAmount(Double budgetAmountUsd) {
        return BigDecimal.valueOf(budgetAmountUsd).multiply(AI_CREDITS_PER_USD);
    }

    /**
     * Returns a brief, safe error summary. Never exposes PAT tokens or
     * full response bodies.
     */
    private static String buildSafeSummary(int status) {
        return switch (status) {
            case 400 -> "Bad request (invalid parameters)";
            case 401 -> "Unauthorized (check PAT token configuration)";
            case 403 -> "Forbidden (PAT lacks Administration:read permission)";
            case 404 -> "Organization not found or API endpoint unavailable";
            case 429 -> "Rate limit exceeded";
            case 500 -> "GitHub internal server error";
            case 503 -> "GitHub service temporarily unavailable";
            default  -> "Unexpected error (HTTP " + status + ")";
        };
    }

    private static String nullToEmpty(String value) {
        return value != null ? value : "";
    }
}
