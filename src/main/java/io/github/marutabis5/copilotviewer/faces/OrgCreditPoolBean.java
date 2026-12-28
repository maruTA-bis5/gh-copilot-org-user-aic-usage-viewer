package io.github.marutabis5.copilotviewer.faces;

import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.faces.chart.UsageTrendChartJsonBuilder;
import io.github.marutabis5.copilotviewer.service.CopilotUsageService;
import io.github.marutabis5.copilotviewer.service.GitHubApiException;
import io.github.marutabis5.copilotviewer.service.ValidationException;
import jakarta.annotation.PostConstruct;
import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.FacesContext;
import jakarta.faces.view.ViewScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.jboss.logging.Logger;

import java.io.Serializable;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * JSF backing bean for the Organisation Credit Pool Overview page.
 */
@Named
@ViewScoped
public class OrgCreditPoolBean implements Serializable {

    private static final Logger LOG = Logger.getLogger(OrgCreditPoolBean.class);
    private static final UsageTrendChartJsonBuilder CHART_JSON_BUILDER = new UsageTrendChartJsonBuilder();
    private static final DateTimeFormatter UTC_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'")
                             .withZone(ZoneOffset.UTC);
    private static final String SERIES_ORG_WIDE = "org-wide";
    private static final String SERIES_MODEL = "model";
    private static final String MODE_PER_DAY = "per-day";
    private static final String MODE_CUMULATIVE = "cumulative";

    @Inject
    CopilotUsageService usageService;

    // ---- Form inputs -------------------------------------------------------
    private YearMonth yearMonth;

    // ---- View state --------------------------------------------------------
    private OrgCreditPoolOverview creditPool;
    private MonthlyUsageReport dailyUsageReport;
    private String chartErrorMessage;
    private boolean chartRefreshFailed;
    private boolean error;
    private String chartSeries = SERIES_ORG_WIDE;
    private String chartMode = MODE_PER_DAY;

    // =========================================================================
    // Lifecycle
    // =========================================================================

    /** Initializes default view state. */
    @PostConstruct
    public void init() {
        chartRefreshFailed = false;
        error = false;
    }

    // =========================================================================
    // Actions
    // =========================================================================

    /** Restores state from URL params and loads overview on initial GET. */
    public void restoreFromParams() {
        if (yearMonth == null) {
            yearMonth = currentUtcMonth();
        }
        loadOverview(yearMonth, false);
    }

    /** Triggered by the Search/Refresh button — redirects to bookmarkable URL. */
    public String search() {
        return "org-credit-pool?faces-redirect=true&includeViewParams=true";
    }

    /**
     * Re-fetches the currently displayed past-month cached overview directly from
     * the GitHub API and overwrites the database cache without redirecting.
     */
    public void forceRefresh() {
        if (!isCanRefetch()) {
            return;
        }
        loadOverview(creditPool.getYearMonth(), true);
    }

    // =========================================================================
    // View helpers
    // =========================================================================

    /** Formatted fetch time for display in the UI (UTC). */
    public String getFetchedAtDisplay() {
        if (creditPool == null) return "";
        return UTC_FORMATTER.format(creditPool.getFetchedAt());
    }

    /** Human-readable data source label for display in the UI. */
    public String getDataSourceDisplay() {
        if (creditPool == null) return "";
        return creditPool.getDataSource() == UsageDataSource.DATABASE ? "Database" : "GitHub API";
    }

    /** Formatted fetch time for the usage trend chart (UTC). */
    public String getChartFetchedAtDisplay() {
        if (dailyUsageReport == null) return "";
        return UTC_FORMATTER.format(dailyUsageReport.getFetchedAt());
    }

    /** Human-readable data source label for the usage trend chart. */
    public String getChartDataSourceDisplay() {
        if (dailyUsageReport == null) return "";
        return dailyUsageReport.getDataSource() == UsageDataSource.DATABASE ? "Database" : "GitHub API";
    }

    /**
     * {@code true} only when a past-month page is currently displayed and either
     * the overview or daily chart is served from the database cache, or the most
     * recent forced refresh failed to reload the daily chart.
     */
    public boolean isCanRefetch() {
        return creditPool != null
                && (creditPool.getDataSource() == UsageDataSource.DATABASE
                        || (dailyUsageReport != null
                                && dailyUsageReport.getDataSource() == UsageDataSource.DATABASE)
                        || chartRefreshFailed)
                && !creditPool.getYearMonth().equals(currentUtcMonth());
    }

    /** {@code true} when the overview was fetched successfully. */
    public boolean isDataLoaded() {
        return creditPool != null;
    }

    /** {@code true} when a current-month overview has a calculated pool capacity. */
    public boolean isCapacityAvailable() {
        return creditPool != null && creditPool.isPoolCapacityAvailable()
                && yearMonth != null && yearMonth.equals(currentUtcMonth());
    }

    /**
     * {@code true} when the current-month overview has zero included capacity and no additional budget.
     */
    public boolean isNoData() {
        return creditPool != null
                && isCapacityAvailable()
                && creditPool.getTotalPoolCapacity().signum() == 0
                && !creditPool.isAdditionalBudgetSet();
    }

    LocalDate todayUtc() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    YearMonth currentUtcMonth() {
        return YearMonth.from(todayUtc());
    }

    /** {@code true} when the last load attempt produced an error. */
    public boolean isError() {
        return error;
    }

    /** {@code true} when the overview loaded successfully but the latest usage trend chart fetch failed. */
    public boolean isChartUnavailable() {
        return creditPool != null && (dailyUsageReport == null || chartErrorMessage != null);
    }

    /** {@code true} when chart data is available to render (including a retained chart after a partial refresh failure). */
    public boolean isChartDataAvailable() {
        return creditPool != null && dailyUsageReport != null;
    }

    /**
     * Returns a safe user-facing explanation when the usage trend chart could not be loaded,
     * or {@code null} when chart data is available.
     *
     * @return chart error message, or {@code null}
     */
    public String getChartErrorMessage() {
        return chartErrorMessage;
    }

    /**
     * Builds the Chart.js 4 configuration JSON for the organization's daily or cumulative usage
     * trend across every calendar day in the loaded report's fetch window
     * ({@code yearMonth.atDay(1)} through {@link MonthlyUsageReport#getCoverageEndDate()}).
     *
     * @return Chart.js 4 JSON string, or an empty string when overview or daily usage is not loaded
     */
    public String getUsageChartJson() {
        if (dailyUsageReport == null || creditPool == null) {
            return "";
        }
        LocalDate startDate = dailyUsageReport.getYearMonth().atDay(1);
        LocalDate endDate = dailyUsageReport.getCoverageEndDate();
        boolean cumulative = MODE_CUMULATIVE.equals(chartMode);
        if (SERIES_MODEL.equals(chartSeries)) {
            return CHART_JSON_BUILDER.buildPerModelSeries(
                    startDate, endDate, dailyUsageReport.getDailyUsages(), cumulative);
        }
        return CHART_JSON_BUILDER.buildSingleTotalSeries(
                startDate,
                endDate,
                dailyUsageReport.getDailyUsages(),
                creditPool.getOrg(),
                cumulative);
    }

    // =========================================================================
    // Getters / setters
    // =========================================================================

    public YearMonth getYearMonth() { return yearMonth; }
    public void setYearMonth(YearMonth yearMonth) { this.yearMonth = yearMonth; }

    public OrgCreditPoolOverview getCreditPool() { return creditPool; }

    /**
     * Returns the selected chart series grouping ({@code "org-wide"} or {@code "model"}).
     *
     * @return active series grouping
     */
    public String getChartSeries() { return chartSeries; }

    /**
     * Updates the chart series grouping, falling back to {@code "org-wide"} for unknown or null values.
     *
     * @param chartSeries requested series grouping
     */
    public void setChartSeries(String chartSeries) {
        this.chartSeries = SERIES_MODEL.equals(chartSeries) ? SERIES_MODEL : SERIES_ORG_WIDE;
    }

    /**
     * Returns the selected chart aggregation mode ({@code "per-day"} or {@code "cumulative"}).
     *
     * @return active aggregation mode
     */
    public String getChartMode() { return chartMode; }

    /**
     * Updates the chart aggregation mode, falling back to {@code "per-day"} for unknown or null values.
     *
     * @param chartMode requested aggregation mode
     */
    public void setChartMode(String chartMode) {
        this.chartMode = MODE_CUMULATIVE.equals(chartMode) ? MODE_CUMULATIVE : MODE_PER_DAY;
    }

    // =========================================================================
    // Private helpers
    // =========================================================================

    private void loadOverview(YearMonth targetYearMonth, boolean forceRefresh) {
        MonthlyUsageReport previousDailyReport = forceRefresh ? dailyUsageReport : null;
        if (!forceRefresh) {
            creditPool = null;
            dailyUsageReport = null;
            chartErrorMessage = null;
            chartRefreshFailed = false;
        }
        error = false;

        try {
            CopilotUsageService.OrgCreditPoolPageData pageData =
                    usageService.getOrgCreditPoolPageData(targetYearMonth, forceRefresh);
            creditPool = pageData.overview();
            if (pageData.dailyUsageReport() != null) {
                dailyUsageReport = pageData.dailyUsageReport();
                chartRefreshFailed = false;
            } else if (forceRefresh
                    && previousDailyReport != null
                    && previousDailyReport.getYearMonth().equals(targetYearMonth)) {
                dailyUsageReport = previousDailyReport;
                chartRefreshFailed = true;
            } else {
                dailyUsageReport = null;
                chartRefreshFailed = forceRefresh;
            }
            if (pageData.isChartUnavailable()) {
                String detail = (pageData.chartErrorDetail() != null
                        && !pageData.chartErrorDetail().isBlank())
                        ? pageData.chartErrorDetail()
                        : "Daily usage data could not be retrieved.";
                chartErrorMessage = detail;
                FacesContext.getCurrentInstance().addMessage(null, new FacesMessage(
                        FacesMessage.SEVERITY_WARN,
                        "Usage trend chart unavailable",
                        detail));
            } else {
                chartErrorMessage = null;
            }
        } catch (ValidationException e) {
            error = true;
            FacesContext.getCurrentInstance().addMessage(null, new FacesMessage(
                    FacesMessage.SEVERITY_WARN,
                    "Invalid input",
                    e.getMessage()));
        } catch (GitHubApiException e) {
            error = true;
            LOG.warnf("GitHub API error for org credit pool month=%s: HTTP %d – %s",
                    targetYearMonth, e.getHttpStatus(), e.getSummary());
            FacesContext.getCurrentInstance().addMessage(null, new FacesMessage(
                    FacesMessage.SEVERITY_ERROR,
                    "GitHub API Error (HTTP %d)".formatted(e.getHttpStatus()),
                    e.getSummary()));
        } catch (Exception e) {
            error = true;
            LOG.errorf(e, "Unexpected error fetching org credit pool for month=%s", targetYearMonth);
            FacesContext.getCurrentInstance().addMessage(null, new FacesMessage(
                    FacesMessage.SEVERITY_FATAL,
                    "Unexpected error",
                    "An unexpected error occurred. Please contact the administrator."));
        }
    }
}
