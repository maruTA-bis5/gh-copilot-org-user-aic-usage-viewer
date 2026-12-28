package io.github.marutabis5.copilotviewer.infrastructure.database;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import io.github.marutabis5.copilotviewer.domain.repository.UsageRepository;
import io.github.marutabis5.copilotviewer.infrastructure.github.GitHubApiUsageRepository;
import jakarta.annotation.Resource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link UsageRepository} implementation backed by PostgreSQL as a read-through
 * cache for past months' usage data.
 */
@ApplicationScoped
public class DatabaseUsageRepository implements UsageRepository {

    private static final Logger LOG = Logger.getLogger(DatabaseUsageRepository.class);

    private static final String SELECT_USER_REPORT_SQL = """
            SELECT m.fetched_at,
                   i.usage_date,
                   i.product,
                   i.sku,
                   i.model,
                   i.unit_type,
                   i.gross_quantity,
                   i.discount_quantity,
                   i.net_quantity,
                   i.net_amount
            FROM user_fetch_manifest m
            LEFT JOIN user_usage_items i
                ON i.org = m.org
               AND i.login = m.login
               AND i.year_month = m.year_month
            WHERE m.org = ? AND m.login = ? AND m.year_month = ?
            ORDER BY i.usage_date, i.id
            """;

    private static final String DELETE_USER_ITEMS_SQL = """
            DELETE FROM user_usage_items
            WHERE org = ? AND login = ? AND year_month = ?
            """;

    private static final String INSERT_USER_ITEM_SQL = """
            INSERT INTO user_usage_items (
                org, login, year_month, usage_date,
                product, sku, model, unit_type,
                gross_quantity, discount_quantity, net_quantity, net_amount
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_USER_MANIFEST_FOR_UPDATE_SQL = """
            SELECT fetched_at
            FROM user_fetch_manifest
            WHERE org = ? AND login = ? AND year_month = ?
            FOR UPDATE
            """;

    private static final String UPDATE_USER_MANIFEST_SQL = """
            UPDATE user_fetch_manifest
            SET fetched_at = ?
            WHERE org = ? AND login = ? AND year_month = ?
            """;

    private static final String INSERT_USER_MANIFEST_SQL = """
            INSERT INTO user_fetch_manifest (org, login, year_month, fetched_at)
            VALUES (?, ?, ?, ?)
            """;

    private static final String DELETE_USER_MANIFEST_SQL = """
            DELETE FROM user_fetch_manifest
            WHERE org = ? AND login = ? AND year_month = ?
            """;

    private static final String SELECT_ORG_POOL_SQL = """
            SELECT total_gross_quantity,
                   total_discount_quantity,
                   total_net_quantity,
                   total_net_amount,
                   additional_budget_credits,
                   prevent_further_usage,
                   fetched_at
            FROM org_pool_usage
            WHERE org = ? AND year_month = ?
            """;

    private static final String SELECT_ORG_POOL_FOR_UPDATE_SQL = """
            SELECT fetched_at
            FROM org_pool_usage
            WHERE org = ? AND year_month = ?
            FOR UPDATE
            """;

    private static final String UPDATE_ORG_POOL_SQL = """
            UPDATE org_pool_usage
            SET total_gross_quantity = ?,
                total_discount_quantity = ?,
                total_net_quantity = ?,
                total_net_amount = ?,
                additional_budget_credits = ?,
                prevent_further_usage = ?,
                fetched_at = ?
            WHERE org = ? AND year_month = ?
            """;

    private static final String INSERT_ORG_POOL_SQL = """
            INSERT INTO org_pool_usage (
                org, year_month,
                total_gross_quantity, total_discount_quantity, total_net_quantity, total_net_amount,
                additional_budget_credits, prevent_further_usage, fetched_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_ORG_DAILY_REPORT_SQL = """
            SELECT m.fetched_at,
                   i.usage_date,
                   i.product,
                   i.sku,
                   i.model,
                   i.unit_type,
                   i.gross_quantity,
                   i.discount_quantity,
                   i.net_quantity,
                   i.net_amount
            FROM org_daily_fetch_manifest m
            LEFT JOIN org_daily_usage_items i
                ON i.org = m.org
               AND i.year_month = m.year_month
            WHERE m.org = ? AND m.year_month = ?
            ORDER BY i.usage_date, i.id
            """;

    private static final String DELETE_ORG_DAILY_ITEMS_SQL = """
            DELETE FROM org_daily_usage_items
            WHERE org = ? AND year_month = ?
            """;

    private static final String INSERT_ORG_DAILY_ITEM_SQL = """
            INSERT INTO org_daily_usage_items (
                org, year_month, usage_date,
                product, sku, model, unit_type,
                gross_quantity, discount_quantity, net_quantity, net_amount
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_ORG_DAILY_MANIFEST_FOR_UPDATE_SQL = """
            SELECT fetched_at
            FROM org_daily_fetch_manifest
            WHERE org = ? AND year_month = ?
            FOR UPDATE
            """;

    private static final String UPDATE_ORG_DAILY_MANIFEST_SQL = """
            UPDATE org_daily_fetch_manifest
            SET fetched_at = ?
            WHERE org = ? AND year_month = ?
            """;

    private static final String INSERT_ORG_DAILY_MANIFEST_SQL = """
            INSERT INTO org_daily_fetch_manifest (org, year_month, fetched_at)
            VALUES (?, ?, ?)
            """;

    private static final String SQL_STATE_UNIQUE_VIOLATION = "23505";

    @Resource(lookup = "java:jboss/datasources/PostgreSQLDS")
    DataSource dataSource;

    @Inject
    GitHubApiUsageRepository apiRepository;

    @Override
    public MonthlyUsageReport findByOrgAndUserAndMonth(String org,
                                                       String login,
                                                       YearMonth yearMonth) {
        Objects.requireNonNull(org, "org must not be null");
        Objects.requireNonNull(login, "login must not be null");
        Objects.requireNonNull(yearMonth, "yearMonth must not be null");

        String orgKey = normalizeKey(org);
        String loginKey = normalizeKey(login);
        String ymKey = yearMonth.toString();

        Optional<MonthlyUsageReport> cached = loadUserReport(org, login, yearMonth, orgKey, loginKey, ymKey);
        if (cached.isPresent()) {
            LOG.debugf("Cache hit for user usage: org=%s, user=%s, yearMonth=%s", orgKey, loginKey, ymKey);
            return cached.get();
        }

        LOG.debugf("Cache miss for user usage: org=%s, user=%s, yearMonth=%s; fetching from GitHub API",
                orgKey, loginKey, ymKey);
        MonthlyUsageReport report = apiRepository.findByOrgAndUserAndMonth(org, login, yearMonth);
        return save(report);
    }

    @Override
    public OrgCreditPoolOverview findOrgCreditPoolUsage(String org, YearMonth yearMonth) {
        Objects.requireNonNull(org, "org must not be null");
        Objects.requireNonNull(yearMonth, "yearMonth must not be null");

        String orgKey = normalizeKey(org);
        String ymKey = yearMonth.toString();

        Optional<OrgCreditPoolOverview> cached = loadOrgPoolOverview(org, yearMonth, orgKey, ymKey);
        if (cached.isPresent()) {
            LOG.debugf("Cache hit for org pool usage: org=%s, yearMonth=%s", orgKey, ymKey);
            return cached.get();
        }

        LOG.debugf("Cache miss for org pool usage: org=%s, yearMonth=%s; fetching from GitHub API",
                orgKey, ymKey);
        OrgCreditPoolOverview overview = apiRepository.findOrgCreditPoolUsage(org, yearMonth);
        return save(overview);
    }

    @Override
    public MonthlyUsageReport findOrgDailyUsage(String org, YearMonth yearMonth) {
        Objects.requireNonNull(org, "org must not be null");
        Objects.requireNonNull(yearMonth, "yearMonth must not be null");

        String orgKey = normalizeKey(org);
        String ymKey = yearMonth.toString();

        Optional<MonthlyUsageReport> cached = loadOrgDailyReport(org, yearMonth, orgKey, ymKey);
        if (cached.isPresent()) {
            LOG.debugf("Cache hit for org daily usage: org=%s, yearMonth=%s", orgKey, ymKey);
            return cached.get();
        }

        LOG.debugf("Cache miss for org daily usage: org=%s, yearMonth=%s; fetching from GitHub API",
                orgKey, ymKey);
        MonthlyUsageReport report = apiRepository.findOrgDailyUsage(org, yearMonth);
        return saveOrgDailyUsage(report);
    }

    @Override
    public Optional<CopilotBillingInfo> findCopilotBillingInfo(String org) {
        return apiRepository.findCopilotBillingInfo(org);
    }

    /**
     * Replaces any cached line items and manifest entry for the report's
     * {@code (org, login, yearMonth)} in a single transaction, skipping snapshots
     * strictly older than the stored {@code fetched_at}. Empty reports
     * ({@link MonthlyUsageReport#isEmpty()}) are never persisted; when a newer or
     * equal-timestamp empty report arrives for a previously cached key, its cached
     * items and manifest row are deleted atomically.
     *
     * @return the winning snapshot: {@code report} if written (or skipped as an
     *         uncached empty report), or the stored newer
     *         {@link UsageDataSource#DATABASE} snapshot if {@code report} was stale
     */
    public MonthlyUsageReport save(MonthlyUsageReport report) {
        Objects.requireNonNull(report, "report must not be null");

        String orgKey = normalizeKey(report.getOrg());
        String loginKey = normalizeKey(report.getLogin());
        String ymKey = report.getYearMonth().toString();
        Instant incomingFetchedAt = report.getFetchedAt();
        OffsetDateTime fetchedAtUtc = incomingFetchedAt.atOffset(ZoneOffset.UTC);

        return runInTransactionWithUniqueRetry(
                "Failed to save monthly usage report for %s/%s %s".formatted(orgKey, loginKey, ymKey),
                conn -> {
                    // Lock manifest row first so concurrent saves for the same key serialize
                    // and strictly older snapshots never overwrite or delete newer cached data.
                    Optional<Instant> storedFetchedAt = lockUserManifestFetchedAt(conn, orgKey, loginKey, ymKey);
                    if (storedFetchedAt.isPresent()) {
                        if (incomingFetchedAt.isBefore(storedFetchedAt.get())) {
                            LOG.debugf("Skipping stale monthly usage report for %s/%s %s (fetchedAt=%s)",
                                    orgKey, loginKey, ymKey, incomingFetchedAt);
                            return loadUserReport(conn, report.getOrg(), report.getLogin(),
                                    report.getYearMonth(), orgKey, loginKey, ymKey)
                                    .orElseThrow(() -> new IllegalStateException(
                                            "Locked manifest row disappeared for %s/%s %s"
                                                    .formatted(orgKey, loginKey, ymKey)));
                        }
                        if (report.isEmpty()) {
                            LOG.debugf("Removing cached monthly usage report for %s/%s %s after newer empty refresh",
                                    orgKey, loginKey, ymKey);
                            try (PreparedStatement deleteItemsPs = conn.prepareStatement(DELETE_USER_ITEMS_SQL)) {
                                deleteItemsPs.setString(1, orgKey);
                                deleteItemsPs.setString(2, loginKey);
                                deleteItemsPs.setString(3, ymKey);
                                deleteItemsPs.executeUpdate();
                            }
                            try (PreparedStatement deleteManifestPs = conn.prepareStatement(DELETE_USER_MANIFEST_SQL)) {
                                deleteManifestPs.setString(1, orgKey);
                                deleteManifestPs.setString(2, loginKey);
                                deleteManifestPs.setString(3, ymKey);
                                deleteManifestPs.executeUpdate();
                            }
                            return report;
                        }
                        try (PreparedStatement updatePs = conn.prepareStatement(UPDATE_USER_MANIFEST_SQL)) {
                            updatePs.setObject(1, fetchedAtUtc);
                            updatePs.setString(2, orgKey);
                            updatePs.setString(3, loginKey);
                            updatePs.setString(4, ymKey);
                            updatePs.executeUpdate();
                        }
                    } else {
                        if (report.isEmpty()) {
                            LOG.debugf("Skipping cache write for empty monthly usage report for %s/%s %s",
                                    orgKey, loginKey, ymKey);
                            return report;
                        }
                        try (PreparedStatement insertPs = conn.prepareStatement(INSERT_USER_MANIFEST_SQL)) {
                            insertPs.setString(1, orgKey);
                            insertPs.setString(2, loginKey);
                            insertPs.setString(3, ymKey);
                            insertPs.setObject(4, fetchedAtUtc);
                            insertPs.executeUpdate();
                        }
                    }

                    try (PreparedStatement deletePs = conn.prepareStatement(DELETE_USER_ITEMS_SQL)) {
                        deletePs.setString(1, orgKey);
                        deletePs.setString(2, loginKey);
                        deletePs.setString(3, ymKey);
                        deletePs.executeUpdate();
                    }

                    try (PreparedStatement insertPs = conn.prepareStatement(INSERT_USER_ITEM_SQL)) {
                        int count = 0;
                        for (DailyUsage day : report.getDailyUsages()) {
                            Date sqlDate = Date.valueOf(day.getDate());
                            for (UsageItem item : day.getItems()) {
                                insertPs.setString(1, orgKey);
                                insertPs.setString(2, loginKey);
                                insertPs.setString(3, ymKey);
                                insertPs.setDate(4, sqlDate);
                                insertPs.setString(5, nullToEmpty(item.getProduct()));
                                insertPs.setString(6, nullToEmpty(item.getSku()));
                                insertPs.setString(7, nullToEmpty(item.getModel()));
                                insertPs.setString(8, nullToEmpty(item.getUnitType()));
                                insertPs.setDouble(9, item.getGrossQuantity());
                                insertPs.setDouble(10, item.getDiscountQuantity());
                                insertPs.setDouble(11, item.getNetQuantity());
                                insertPs.setDouble(12, item.getNetAmount());
                                insertPs.addBatch();
                                count++;
                            }
                        }
                        if (count > 0) {
                            insertPs.executeBatch();
                        }
                    }
                    return report;
                });
    }

    /**
     * Upserts the monthly organization credit-pool totals and additional-budget snapshot,
     * skipping snapshots strictly older than the stored {@code fetched_at}.
     * {@link OrgCreditPoolOverview#getTotalPoolCapacity()} is never persisted.
     *
     * @return the winning snapshot: {@code overview} if written, or the stored newer
     *         {@link UsageDataSource#DATABASE} snapshot if {@code overview} was stale
     */
    public OrgCreditPoolOverview save(OrgCreditPoolOverview overview) {
        Objects.requireNonNull(overview, "overview must not be null");

        String orgKey = normalizeKey(overview.getOrg());
        String ymKey = overview.getYearMonth().toString();
        Instant incomingFetchedAt = overview.getFetchedAt();
        OffsetDateTime fetchedAtUtc = incomingFetchedAt.atOffset(ZoneOffset.UTC);

        return runInTransactionWithUniqueRetry(
                "Failed to save org pool usage for %s %s".formatted(orgKey, ymKey),
                conn -> {
                    Optional<Instant> storedFetchedAt = lockOrgPoolFetchedAt(conn, orgKey, ymKey);
                    if (storedFetchedAt.isPresent()) {
                        if (incomingFetchedAt.isBefore(storedFetchedAt.get())) {
                            LOG.debugf("Skipping stale org pool usage for %s %s (incoming=%s < stored=%s)",
                                    orgKey, ymKey, incomingFetchedAt, storedFetchedAt.get());
                            return loadOrgPoolOverview(conn, overview.getOrg(), overview.getYearMonth(),
                                    orgKey, ymKey)
                                    .orElseThrow(() -> new IllegalStateException(
                                            "Locked org pool row disappeared for %s %s"
                                                    .formatted(orgKey, ymKey)));
                        }
                        try (PreparedStatement updatePs = conn.prepareStatement(UPDATE_ORG_POOL_SQL)) {
                            updatePs.setBigDecimal(1, overview.getTotalGrossQuantity());
                            updatePs.setBigDecimal(2, overview.getTotalDiscountQuantity());
                            updatePs.setBigDecimal(3, overview.getTotalNetQuantity());
                            updatePs.setBigDecimal(4, overview.getTotalNetAmount());
                            setNullableBigDecimal(updatePs, 5, overview.getAdditionalBudgetCredits());
                            updatePs.setBoolean(6, overview.isPreventFurtherUsage());
                            updatePs.setObject(7, fetchedAtUtc);
                            updatePs.setString(8, orgKey);
                            updatePs.setString(9, ymKey);
                            updatePs.executeUpdate();
                        }
                    } else {
                        try (PreparedStatement insertPs = conn.prepareStatement(INSERT_ORG_POOL_SQL)) {
                            insertPs.setString(1, orgKey);
                            insertPs.setString(2, ymKey);
                            insertPs.setBigDecimal(3, overview.getTotalGrossQuantity());
                            insertPs.setBigDecimal(4, overview.getTotalDiscountQuantity());
                            insertPs.setBigDecimal(5, overview.getTotalNetQuantity());
                            insertPs.setBigDecimal(6, overview.getTotalNetAmount());
                            setNullableBigDecimal(insertPs, 7, overview.getAdditionalBudgetCredits());
                            insertPs.setBoolean(8, overview.isPreventFurtherUsage());
                            insertPs.setObject(9, fetchedAtUtc);
                            insertPs.executeUpdate();
                        }
                    }
                    return overview;
                });
    }

    /**
     * Replaces any cached org-wide daily line items and manifest entry for the report's
     * {@code (org, yearMonth)} in a single transaction, skipping snapshots strictly older
     * than the stored {@code fetched_at}.
     *
     * @return the winning snapshot: {@code report} if written, or the stored newer
     *         {@link UsageDataSource#DATABASE} snapshot if {@code report} was stale
     */
    public MonthlyUsageReport saveOrgDailyUsage(MonthlyUsageReport report) {
        Objects.requireNonNull(report, "report must not be null");

        String orgKey = normalizeKey(report.getOrg());
        String ymKey = report.getYearMonth().toString();
        Instant incomingFetchedAt = report.getFetchedAt();
        OffsetDateTime fetchedAtUtc = incomingFetchedAt.atOffset(ZoneOffset.UTC);

        return runInTransactionWithUniqueRetry(
                "Failed to save org daily usage report for %s %s".formatted(orgKey, ymKey),
                conn -> {
                    boolean applied = upsertOrgDailyManifestIfNotOlder(
                            conn, orgKey, ymKey, incomingFetchedAt, fetchedAtUtc);
                    if (!applied) {
                        LOG.debugf("Skipping stale org daily usage report for %s %s (fetchedAt=%s)",
                                orgKey, ymKey, incomingFetchedAt);
                        return loadOrgDailyReport(conn, report.getOrg(),
                                report.getYearMonth(), orgKey, ymKey)
                                .orElseThrow(() -> new IllegalStateException(
                                        "Locked org daily manifest row disappeared for %s %s"
                                                .formatted(orgKey, ymKey)));
                    }

                    try (PreparedStatement deletePs = conn.prepareStatement(DELETE_ORG_DAILY_ITEMS_SQL)) {
                        deletePs.setString(1, orgKey);
                        deletePs.setString(2, ymKey);
                        deletePs.executeUpdate();
                    }

                    if (!report.getDailyUsages().isEmpty()) {
                        try (PreparedStatement insertPs = conn.prepareStatement(INSERT_ORG_DAILY_ITEM_SQL)) {
                            int count = 0;
                            for (DailyUsage day : report.getDailyUsages()) {
                                Date sqlDate = Date.valueOf(day.getDate());
                                for (UsageItem item : day.getItems()) {
                                    insertPs.setString(1, orgKey);
                                    insertPs.setString(2, ymKey);
                                    insertPs.setDate(3, sqlDate);
                                    insertPs.setString(4, nullToEmpty(item.getProduct()));
                                    insertPs.setString(5, nullToEmpty(item.getSku()));
                                    insertPs.setString(6, nullToEmpty(item.getModel()));
                                    insertPs.setString(7, nullToEmpty(item.getUnitType()));
                                    insertPs.setDouble(8, item.getGrossQuantity());
                                    insertPs.setDouble(9, item.getDiscountQuantity());
                                    insertPs.setDouble(10, item.getNetQuantity());
                                    insertPs.setDouble(11, item.getNetAmount());
                                    insertPs.addBatch();
                                    count++;
                                }
                            }
                            if (count > 0) {
                                insertPs.executeBatch();
                            }
                        }
                    }
                    return report;
                });
    }

    @FunctionalInterface
    private interface SqlTransactionAction<T> {
        T execute(Connection conn) throws SQLException;
    }

    private <T> T runInTransactionWithUniqueRetry(String errorMessage, SqlTransactionAction<T> action) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try (Connection conn = dataSource.getConnection()) {
                boolean originalAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                Throwable primaryError = null;
                try {
                    T result = action.execute(conn);
                    conn.commit();
                    return result;
                } catch (Throwable ex) {
                    primaryError = ex;
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackEx) {
                        ex.addSuppressed(rollbackEx);
                    }
                    if (ex instanceof SQLException sqlEx
                            && attempt == 0
                            && isUniqueViolation(sqlEx)) {
                        continue;
                    }
                    if (ex instanceof SQLException sqlEx) {
                        throw new IllegalStateException(errorMessage, sqlEx);
                    }
                    throw ex;
                } finally {
                    try {
                        conn.setAutoCommit(originalAutoCommit);
                    } catch (SQLException autoCommitEx) {
                        if (primaryError != null) {
                            primaryError.addSuppressed(autoCommitEx);
                        } else {
                            throw new IllegalStateException("Failed to restore autoCommit state", autoCommitEx);
                        }
                    }
                }
            } catch (SQLException ex) {
                if (attempt == 0 && isUniqueViolation(ex)) {
                    continue;
                }
                throw new IllegalStateException(errorMessage, ex);
            }
        }
        throw new IllegalStateException(errorMessage);
    }

    private Optional<Instant> lockUserManifestFetchedAt(Connection conn,
                                                        String orgKey,
                                                        String loginKey,
                                                        String ymKey) throws SQLException {
        try (PreparedStatement selectPs = conn.prepareStatement(SELECT_USER_MANIFEST_FOR_UPDATE_SQL)) {
            selectPs.setString(1, orgKey);
            selectPs.setString(2, loginKey);
            selectPs.setString(3, ymKey);
            try (ResultSet rs = selectPs.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(rs.getObject("fetched_at", OffsetDateTime.class).toInstant());
            }
        }
    }

    private Optional<Instant> lockOrgPoolFetchedAt(Connection conn,
                                                   String orgKey,
                                                   String ymKey) throws SQLException {
        try (PreparedStatement selectPs = conn.prepareStatement(SELECT_ORG_POOL_FOR_UPDATE_SQL)) {
            selectPs.setString(1, orgKey);
            selectPs.setString(2, ymKey);
            try (ResultSet rs = selectPs.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(rs.getObject("fetched_at", OffsetDateTime.class).toInstant());
            }
        }
    }

    private boolean upsertOrgDailyManifestIfNotOlder(Connection conn,
                                                     String orgKey,
                                                     String ymKey,
                                                     Instant incomingFetchedAt,
                                                     OffsetDateTime fetchedAtUtc) throws SQLException {
        Optional<Instant> storedFetchedAt = lockOrgDailyManifestFetchedAt(conn, orgKey, ymKey);
        if (storedFetchedAt.isPresent()) {
            if (incomingFetchedAt.isBefore(storedFetchedAt.get())) {
                return false;
            }
            try (PreparedStatement updatePs = conn.prepareStatement(UPDATE_ORG_DAILY_MANIFEST_SQL)) {
                updatePs.setObject(1, fetchedAtUtc);
                updatePs.setString(2, orgKey);
                updatePs.setString(3, ymKey);
                updatePs.executeUpdate();
            }
            return true;
        }
        try (PreparedStatement insertPs = conn.prepareStatement(INSERT_ORG_DAILY_MANIFEST_SQL)) {
            insertPs.setString(1, orgKey);
            insertPs.setString(2, ymKey);
            insertPs.setObject(3, fetchedAtUtc);
            insertPs.executeUpdate();
        }
        return true;
    }

    private Optional<Instant> lockOrgDailyManifestFetchedAt(Connection conn,
                                                            String orgKey,
                                                            String ymKey) throws SQLException {
        try (PreparedStatement selectPs = conn.prepareStatement(SELECT_ORG_DAILY_MANIFEST_FOR_UPDATE_SQL)) {
            selectPs.setString(1, orgKey);
            selectPs.setString(2, ymKey);
            try (ResultSet rs = selectPs.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(rs.getObject("fetched_at", OffsetDateTime.class).toInstant());
            }
        }
    }

    private static void setNullableBigDecimal(PreparedStatement ps, int index, BigDecimal value)
            throws SQLException {
        if (value != null) {
            ps.setBigDecimal(index, value);
        } else {
            ps.setNull(index, Types.NUMERIC);
        }
    }

    private static boolean isUniqueViolation(SQLException ex) {
        return SQL_STATE_UNIQUE_VIOLATION.equals(ex.getSQLState());
    }

    private Optional<MonthlyUsageReport> loadUserReport(String org,
                                                        String login,
                                                        YearMonth yearMonth,
                                                        String orgKey,
                                                        String loginKey,
                                                        String ymKey) {
        try (Connection conn = dataSource.getConnection()) {
            return loadUserReport(conn, org, login, yearMonth, orgKey, loginKey, ymKey);
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to load monthly usage report for %s/%s %s".formatted(orgKey, loginKey, ymKey),
                    ex);
        }
    }

    private Optional<MonthlyUsageReport> loadUserReport(Connection conn,
                                                        String org,
                                                        String login,
                                                        YearMonth yearMonth,
                                                        String orgKey,
                                                        String loginKey,
                                                        String ymKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_USER_REPORT_SQL)) {
            ps.setString(1, orgKey);
            ps.setString(2, loginKey);
            ps.setString(3, ymKey);

            try (ResultSet rs = ps.executeQuery()) {
                return readMonthlyUsageReport(rs, org, login, yearMonth);
            }
        }
    }

    private Optional<MonthlyUsageReport> loadOrgDailyReport(String org,
                                                            YearMonth yearMonth,
                                                            String orgKey,
                                                            String ymKey) {
        try (Connection conn = dataSource.getConnection()) {
            return loadOrgDailyReport(conn, org, yearMonth, orgKey, ymKey);
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to load org daily usage report for %s %s".formatted(orgKey, ymKey),
                    ex);
        }
    }

    private Optional<MonthlyUsageReport> loadOrgDailyReport(Connection conn,
                                                            String org,
                                                            YearMonth yearMonth,
                                                            String orgKey,
                                                            String ymKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ORG_DAILY_REPORT_SQL)) {
            ps.setString(1, orgKey);
            ps.setString(2, ymKey);

            try (ResultSet rs = ps.executeQuery()) {
                return readMonthlyUsageReport(rs, org, "", yearMonth);
            }
        }
    }

    private static Optional<MonthlyUsageReport> readMonthlyUsageReport(ResultSet rs,
                                                                       String org,
                                                                       String login,
                                                                       YearMonth yearMonth) throws SQLException {
        Instant fetchedAt = null;
        Map<LocalDate, List<UsageItem>> byDate = new LinkedHashMap<>();

        while (rs.next()) {
            if (fetchedAt == null) {
                OffsetDateTime odt = rs.getObject("fetched_at", OffsetDateTime.class);
                fetchedAt = odt.toInstant();
            }
            Date sqlDate = rs.getDate("usage_date");
            if (sqlDate != null) {
                LocalDate date = sqlDate.toLocalDate();
                UsageItem item = new UsageItem(
                        rs.getString("product"),
                        rs.getString("sku"),
                        rs.getString("model"),
                        rs.getString("unit_type"),
                        rs.getDouble("gross_quantity"),
                        rs.getDouble("discount_quantity"),
                        rs.getDouble("net_quantity"),
                        rs.getDouble("net_amount"));
                byDate.computeIfAbsent(date, ignored -> new ArrayList<>()).add(item);
            }
        }

        if (fetchedAt == null) {
            return Optional.empty();
        }

        List<DailyUsage> dailyUsages = byDate.entrySet().stream()
                .map(entry -> new DailyUsage(entry.getKey(), entry.getValue()))
                .toList();

        return Optional.of(new MonthlyUsageReport(
                org,
                login,
                yearMonth,
                dailyUsages,
                fetchedAt,
                yearMonth.atEndOfMonth(),
                null,
                false,
                null,
                null,
                false,
                false,
                false,
                UsageDataSource.DATABASE));
    }

    private Optional<OrgCreditPoolOverview> loadOrgPoolOverview(String org,
                                                                YearMonth yearMonth,
                                                                String orgKey,
                                                                String ymKey) {
        try (Connection conn = dataSource.getConnection()) {
            return loadOrgPoolOverview(conn, org, yearMonth, orgKey, ymKey);
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to load org pool usage for %s %s".formatted(orgKey, ymKey),
                    ex);
        }
    }

    private Optional<OrgCreditPoolOverview> loadOrgPoolOverview(Connection conn,
                                                                String org,
                                                                YearMonth yearMonth,
                                                                String orgKey,
                                                                String ymKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_ORG_POOL_SQL)) {
            ps.setString(1, orgKey);
            ps.setString(2, ymKey);

            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }

                BigDecimal totalGross = rs.getBigDecimal("total_gross_quantity");
                BigDecimal totalDiscount = rs.getBigDecimal("total_discount_quantity");
                BigDecimal totalNet = rs.getBigDecimal("total_net_quantity");
                BigDecimal totalAmount = rs.getBigDecimal("total_net_amount");
                BigDecimal additionalBudget = rs.getBigDecimal("additional_budget_credits");
                boolean preventFurtherUsage = rs.getBoolean("prevent_further_usage");
                Instant fetchedAt = rs.getObject("fetched_at", OffsetDateTime.class).toInstant();

                return Optional.of(new OrgCreditPoolOverview(
                        org,
                        yearMonth,
                        totalGross,
                        totalDiscount,
                        totalNet,
                        totalAmount,
                        null,
                        additionalBudget,
                        preventFurtherUsage,
                        fetchedAt,
                        UsageDataSource.DATABASE));
            }
        }
    }

    private static String normalizeKey(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String nullToEmpty(String value) {
        return value != null ? value : "";
    }
}
