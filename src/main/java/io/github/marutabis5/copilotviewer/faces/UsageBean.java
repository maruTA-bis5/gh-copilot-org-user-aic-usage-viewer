package io.github.marutabis5.copilotviewer.faces;

import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.faces.chart.UsageTrendChartJsonBuilder;
import io.github.marutabis5.copilotviewer.service.CopilotUsageService;
import io.github.marutabis5.copilotviewer.service.GitHubApiException;
import io.github.marutabis5.copilotviewer.service.ValidationException;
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
 * JSF backing bean for the Copilot AI credit usage search page.
 */
@Named
@ViewScoped
public class UsageBean implements Serializable {

    private static final Logger LOG = Logger.getLogger(UsageBean.class);
    private static final UsageTrendChartJsonBuilder CHART_JSON_BUILDER = new UsageTrendChartJsonBuilder();
    private static final DateTimeFormatter UTC_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'")
                             .withZone(ZoneOffset.UTC);
    private static final String SERIES_USER = "user";
    private static final String SERIES_MODEL = "model";
    private static final String MODE_PER_DAY = "per-day";
    private static final String MODE_CUMULATIVE = "cumulative";

    @Inject
    CopilotUsageService usageService;

    // ---- Form inputs -------------------------------------------------------
    private String login;
    private YearMonth yearMonth;

    // ---- View state --------------------------------------------------------
    private MonthlyUsageReport report;
    private String chartSeries = SERIES_USER;
    private String chartMode = MODE_PER_DAY;

    // =========================================================================
    // Actions
    // =========================================================================

    /**
     * Triggered by the Search button.
     * Navigates to a bookmarkable URL including {@code login}/{@code yearMonth}
     * as view parameters.
     */
    public String search() {
        return "index?faces-redirect=true&includeViewParams=true";
    }

    /** Restores report state from bookmarkable query parameters on GET requests. */
    public void restoreFromParams() {
        if (login == null || login.isBlank() || yearMonth == null) {
            return;
        }

        loadReport(login, yearMonth, false);
    }

    /**
     * Re-fetches the currently displayed past-month cached report directly from
     * the GitHub API and overwrites the database cache without redirecting.
     */
    public void forceRefresh() {
        if (!isCanRefetch()) {
            return;
        }
        loadReport(report.getLogin(), report.getYearMonth(), true);
    }

    // =========================================================================
    // Private helpers
    // =========================================================================

    private void loadReport(String targetLogin, YearMonth targetYearMonth, boolean forceRefresh) {
        FacesContext ctx = FacesContext.getCurrentInstance();
        if (!forceRefresh) {
            report = null;
        }

        try {
            MonthlyUsageReport loaded = usageService.findUsage(
                    targetLogin, targetYearMonth.toString(), forceRefresh);
            report = loaded;
            if (report.isIncludedCreditsUnavailable()) {
                ctx.addMessage(null, new FacesMessage(
                        FacesMessage.SEVERITY_WARN,
                        "Seat included credits unavailable",
                        "Copilot billing information could not be retrieved. "
                                + "Check the subscription and API access permissions."));
            }
        } catch (ValidationException e) {
            ctx.addMessage(null, new FacesMessage(
                    FacesMessage.SEVERITY_WARN,
                    "Invalid input",
                    e.getMessage()));
        } catch (GitHubApiException e) {
            LOG.warnf("GitHub API error for user=%s month=%s: HTTP %d – %s",
                    targetLogin, targetYearMonth, e.getHttpStatus(), e.getSummary());
            ctx.addMessage(null, new FacesMessage(
                    FacesMessage.SEVERITY_ERROR,
                    "GitHub API Error (HTTP %d)".formatted(e.getHttpStatus()),
                    e.getSummary()));
        } catch (Exception e) {
            LOG.errorf(e, "Unexpected error for user=%s month=%s", targetLogin, targetYearMonth);
            ctx.addMessage(null, new FacesMessage(
                    FacesMessage.SEVERITY_FATAL,
                    "Unexpected error",
                    "An unexpected error occurred. Please contact the administrator."));
        }
    }

    // =========================================================================
    // View helpers
    // =========================================================================

    /** Formatted fetch time for display in the UI (UTC). */
    public String getFetchedAtDisplay() {
        if (report == null) return "";
        return UTC_FORMATTER.format(report.getFetchedAt());
    }

    /** Human-readable data source label for display in the UI. */
    public String getDataSourceDisplay() {
        if (report == null) return "";
        return report.getDataSource() == UsageDataSource.DATABASE ? "Database" : "GitHub API";
    }

    /**
     * {@code true} only when a past-month report served from the database cache
     * is currently displayed.
     */
    public boolean isCanRefetch() {
        return report != null
                && report.getDataSource() == UsageDataSource.DATABASE
                && !isCurrentMonth();
    }

    /** {@code true} when a successful search returned zero usage items. */
    public boolean isNoData() {
        return report != null && report.isEmpty();
    }

    /** {@code true} when the report has data to display. */
    public boolean isHasData() {
        return report != null && (!report.isEmpty() || report.getIncludedCredits() != null
                || report.isIncludedCreditsUnavailable());
    }

    /** {@code true} when the report covers the current UTC month. */
    public boolean isCurrentMonth() {
        return report != null && report.getYearMonth().equals(YearMonth.from(todayUtc()));
    }

    LocalDate todayUtc() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    /**
     * Builds the Chart.js 4 configuration JSON for the user's daily or cumulative usage trend
     * across every calendar day in the loaded report's fetch window
     * ({@code yearMonth.atDay(1)} through {@link MonthlyUsageReport#getCoverageEndDate()}).
     *
     * @return Chart.js 4 JSON string, or an empty string when no report is loaded
     */
    public String getUsageChartJson() {
        if (report == null) {
            return "";
        }
        LocalDate startDate = report.getYearMonth().atDay(1);
        LocalDate endDate = report.getCoverageEndDate();
        boolean cumulative = MODE_CUMULATIVE.equals(chartMode);
        if (SERIES_MODEL.equals(chartSeries)) {
            return CHART_JSON_BUILDER.buildPerModelSeries(
                    startDate, endDate, report.getDailyUsages(), cumulative);
        }
        return CHART_JSON_BUILDER.buildSingleTotalSeries(
                startDate, endDate, report.getDailyUsages(), report.getLogin(), cumulative);
    }

    // =========================================================================
    // Getters / setters
    // =========================================================================

    public String getLogin() { return login; }
    public void setLogin(String login) { this.login = login; }

    public YearMonth getYearMonth() { return yearMonth; }
    public void setYearMonth(YearMonth yearMonth) { this.yearMonth = yearMonth; }

    public MonthlyUsageReport getReport() { return report; }

    /**
     * Returns the selected chart series grouping ({@code "user"} or {@code "model"}).
     *
     * @return active series grouping
     */
    public String getChartSeries() { return chartSeries; }

    /**
     * Updates the chart series grouping, falling back to {@code "user"} for unknown or null values.
     *
     * @param chartSeries requested series grouping
     */
    public void setChartSeries(String chartSeries) {
        this.chartSeries = SERIES_MODEL.equals(chartSeries) ? SERIES_MODEL : SERIES_USER;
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
}
