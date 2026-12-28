package io.github.marutabis5.copilotviewer.domain.repository;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;

import java.time.YearMonth;
import java.util.Optional;

/**
 * Port for fetching/storing per-user Copilot AI credit usage data.
 *
 * <p>{@link io.github.marutabis5.copilotviewer.infrastructure.github.GitHubApiUsageRepository}
 * serves real-time GitHub API data for the current UTC month, while
 * {@link io.github.marutabis5.copilotviewer.infrastructure.database.DatabaseUsageRepository}
 * provides a PostgreSQL read-through cache for past months.</p>
 */
public interface UsageRepository {

    /**
     * Retrieves the monthly AI credit usage report for the given user in the given org.
     *
     * @param org       GitHub organisation name (case-insensitive)
     * @param login     GitHub user login (case-insensitive)
     * @param yearMonth the target month
     * @return a {@link MonthlyUsageReport}; never {@code null}
     * @throws io.github.marutabis5.copilotviewer.service.GitHubApiException if the upstream
     *         API call fails after all retries
     */
    MonthlyUsageReport findByOrgAndUserAndMonth(String org, String login, YearMonth yearMonth);

    /**
     * Retrieves aggregated organisation-wide AI credit usage for the entire
     * given month. Pool capacity is calculated separately by the service.
     *
     * @param org       GitHub organisation name
     * @param yearMonth the target month
     * @return an {@link OrgCreditPoolOverview} with aggregated totals; never {@code null}
     * @throws io.github.marutabis5.copilotviewer.service.GitHubApiException if the upstream
     *         API call fails after all retries
     */
    OrgCreditPoolOverview findOrgCreditPoolUsage(String org, YearMonth yearMonth);

    /**
     * Retrieves day-by-day organisation-wide AI credit usage for the given month.
     *
     * @param org       GitHub organisation name
     * @param yearMonth the target month
     * @return a {@link MonthlyUsageReport} with daily/per-model detail; never {@code null}
     * @throws io.github.marutabis5.copilotviewer.service.GitHubApiException if the upstream
     *         API call fails after all retries
     */
    MonthlyUsageReport findOrgDailyUsage(String org, YearMonth yearMonth);

    /**
     * Retrieves the Copilot billing subscription information for the given org.
     *
     * @param org GitHub organisation name
     * @return an {@link Optional} containing the billing info, or empty if unavailable
     * @throws io.github.marutabis5.copilotviewer.service.GitHubApiException if the upstream
     *         API call fails after all retries
     */
    Optional<CopilotBillingInfo> findCopilotBillingInfo(String org);
}
