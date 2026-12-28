package io.github.marutabis5.copilotviewer.faces;

import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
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
    private static final DateTimeFormatter UTC_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'")
                             .withZone(ZoneOffset.UTC);

    @Inject
    CopilotUsageService usageService;

    // ---- Form inputs -------------------------------------------------------
    private String login;
    private YearMonth yearMonth;

    // ---- View state --------------------------------------------------------
    private MonthlyUsageReport report;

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
            MonthlyUsageReport loaded = forceRefresh
                    ? usageService.findUsage(targetLogin, targetYearMonth.toString(), true)
                    : usageService.findUsage(targetLogin, targetYearMonth.toString());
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
        return report != null && report.getYearMonth().equals(currentUtcMonth());
    }

    YearMonth currentUtcMonth() {
        return YearMonth.now(ZoneOffset.UTC);
    }

    // =========================================================================
    // Getters / setters
    // =========================================================================

    public String getLogin() { return login; }
    public void setLogin(String login) { this.login = login; }

    public YearMonth getYearMonth() { return yearMonth; }
    public void setYearMonth(YearMonth yearMonth) { this.yearMonth = yearMonth; }

    public MonthlyUsageReport getReport() { return report; }
}
