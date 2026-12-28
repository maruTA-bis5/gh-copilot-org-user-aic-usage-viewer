package io.github.marutabis5.copilotviewer.infrastructure.database;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import io.github.marutabis5.copilotviewer.infrastructure.github.GitHubApiUsageRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DatabaseUsageRepositoryTest {

    private static PostgreSQLContainer postgres;
    private static PGSimpleDataSource pgDataSource;

    @Mock
    GitHubApiUsageRepository apiRepository;

    private DatabaseUsageRepository repository;

    @BeforeAll
    static void startContainer() {
        postgres = new PostgreSQLContainer("postgres:17-alpine");
        postgres.start();

        pgDataSource = new PGSimpleDataSource();
        pgDataSource.setURL(postgres.getJdbcUrl());
        pgDataSource.setUser(postgres.getUsername());
        pgDataSource.setPassword(postgres.getPassword());

        DatabaseMigrationRunner migrationRunner = new DatabaseMigrationRunner();
        migrationRunner.dataSource = pgDataSource;
        migrationRunner.onStart(new Object());
    }

    @AfterAll
    static void stopContainer() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void setUp() throws SQLException {
        try (Connection conn = pgDataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("TRUNCATE TABLE user_usage_items, user_fetch_manifest, org_pool_usage, org_daily_usage_items, org_daily_fetch_manifest");
        }

        repository = new DatabaseUsageRepository();
        repository.dataSource = pgDataSource;
        repository.apiRepository = apiRepository;
    }

    @Test
    void userReport_roundTrip_preservesItemsOrderAndFetchedAt() {
        YearMonth ym = YearMonth.of(2025, 11);
        Instant fetchedAt = Instant.parse("2026-01-10T12:34:56.123456Z");
        UsageItem item1 = new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 10.5, 5.25, 5.25, 1.25);
        UsageItem item2 = new UsageItem("Copilot", "AI Credits", "claude-3.5", "credits", 2.0, 0.0, 2.0, 0.5);
        UsageItem day2Item = new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 4.0, 4.0, 0.0, 0.0);

        MonthlyUsageReport toSave = report(
                "My-Org", "Alice", ym,
                List.of(
                        new DailyUsage(LocalDate.of(2025, 11, 2), List.of(day2Item)),
                        new DailyUsage(LocalDate.of(2025, 11, 1), List.of(item1, item2))),
                fetchedAt);

        repository.save(toSave);
        MonthlyUsageReport loaded = repository.findByOrgAndUserAndMonth("My-Org", "Alice", ym);

        assertThat(loaded.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(loaded.getOrg()).isEqualTo("My-Org");
        assertThat(loaded.getLogin()).isEqualTo("Alice");
        assertThat(loaded.getYearMonth()).isEqualTo(ym);
        assertThat(loaded.getCoverageEndDate()).isEqualTo(ym.atEndOfMonth());
        assertThat(loaded.getFetchedAt()).isEqualTo(fetchedAt);
        assertThat(loaded.getDailyUsages()).hasSize(2);
        assertThat(loaded.getDailyUsages().get(0).getDate()).isEqualTo(LocalDate.of(2025, 11, 1));
        assertThat(loaded.getDailyUsages().get(0).getItems()).containsExactly(item1, item2);
        assertThat(loaded.getDailyUsages().get(1).getDate()).isEqualTo(LocalDate.of(2025, 11, 2));
        assertThat(loaded.getDailyUsages().get(1).getItems()).containsExactly(day2Item);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void userReport_emptyReportOnCacheMiss_isNotPersisted() throws SQLException {
        YearMonth ym = YearMonth.of(2025, 10);
        Instant fetchedAt = Instant.parse("2025-11-05T08:00:00Z");
        MonthlyUsageReport emptyApiReport = report(
                "my-org", "bob", ym, List.of(), fetchedAt);
        when(apiRepository.findByOrgAndUserAndMonth("my-org", "bob", ym))
                .thenReturn(emptyApiReport);

        MonthlyUsageReport first = repository.findByOrgAndUserAndMonth("my-org", "bob", ym);
        MonthlyUsageReport second = repository.findByOrgAndUserAndMonth("my-org", "bob", ym);

        assertThat(first.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(first.isEmpty()).isTrue();
        assertThat(second.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(second.isEmpty()).isTrue();
        assertThat(countRows("user_fetch_manifest", "my-org", "bob", ym)).isZero();
        assertThat(countRows("user_usage_items", "my-org", "bob", ym)).isZero();
        verify(apiRepository, times(2)).findByOrgAndUserAndMonth("my-org", "bob", ym);
    }

    @Test
    void userReport_cacheKeysAreCaseInsensitive() {
        YearMonth ym = YearMonth.of(2025, 9);
        Instant fetchedAt = Instant.parse("2025-10-01T00:00:00Z");
        MonthlyUsageReport saved = report(
                "My-Org", "OctoCat", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(
                        new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 3, 1, 2, 0.5)))),
                fetchedAt);

        repository.save(saved);
        MonthlyUsageReport loaded = repository.findByOrgAndUserAndMonth("my-org", "octocat", ym);

        assertThat(loaded.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(loaded.getOrg()).isEqualTo("my-org");
        assertThat(loaded.getLogin()).isEqualTo("octocat");
        assertThat(loaded.getTotalGrossQuantity()).isEqualTo(3.0);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void userReport_saveOverwritesExistingItemsAndManifest() throws SQLException {
        YearMonth ym = YearMonth.of(2025, 8);
        Instant firstFetched = Instant.parse("2025-09-01T10:00:00Z");
        Instant secondFetched = Instant.parse("2025-09-02T11:00:00Z");

        repository.save(report(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(
                        new UsageItem("Copilot", "AI Credits", "old-model", "credits", 10, 5, 5, 1.0)))),
                firstFetched));

        UsageItem updatedItem = new UsageItem("Copilot", "AI Credits", "new-model", "credits", 20, 8, 12, 2.5);
        repository.save(report(
                "ORG", "ALICE", ym,
                List.of(new DailyUsage(ym.atDay(5), List.of(updatedItem))),
                secondFetched));

        MonthlyUsageReport loaded = repository.findByOrgAndUserAndMonth("org", "alice", ym);

        assertThat(loaded.getFetchedAt()).isEqualTo(secondFetched);
        assertThat(loaded.getDailyUsages()).hasSize(1);
        assertThat(loaded.getDailyUsages().get(0).getDate()).isEqualTo(ym.atDay(5));
        assertThat(loaded.getDailyUsages().get(0).getItems()).containsExactly(updatedItem);

        // Overwriting with a newer empty report deletes both items and manifest row
        Instant thirdFetched = Instant.parse("2025-09-03T12:00:00Z");
        MonthlyUsageReport emptyResult = repository.save(report("org", "alice", ym, List.of(), thirdFetched));

        assertThat(emptyResult.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(emptyResult.isEmpty()).isTrue();
        assertThat(emptyResult.getFetchedAt()).isEqualTo(thirdFetched);
        assertThat(countRows("user_fetch_manifest", "org", "alice", ym)).isZero();
        assertThat(countRows("user_usage_items", "org", "alice", ym)).isZero();
        verifyNoInteractions(apiRepository);
    }

    @Test
    void userReport_staleEmptyReportDoesNotDeleteNewerCachedReport() throws SQLException {
        YearMonth ym = YearMonth.of(2025, 8);
        Instant older = Instant.parse("2025-09-01T10:00:00Z");
        Instant newer = Instant.parse("2025-09-02T10:00:00Z");
        UsageItem cachedItem = new UsageItem("Copilot", "AI Credits", "cached-model", "credits", 12, 6, 6, 1.5);

        repository.save(report(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(3), List.of(cachedItem))),
                newer));

        MonthlyUsageReport staleEmptyResult = repository.save(report("Org", "Alice", ym, List.of(), older));

        assertThat(staleEmptyResult.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(staleEmptyResult.getOrg()).isEqualTo("Org");
        assertThat(staleEmptyResult.getLogin()).isEqualTo("Alice");
        assertThat(staleEmptyResult.getFetchedAt()).isEqualTo(newer);
        assertThat(staleEmptyResult.getDailyUsages()).singleElement().satisfies(day -> {
            assertThat(day.getDate()).isEqualTo(ym.atDay(3));
            assertThat(day.getItems()).containsExactly(cachedItem);
        });
        assertThat(countRows("user_fetch_manifest", "org", "alice", ym)).isEqualTo(1);
        assertThat(countRows("user_usage_items", "org", "alice", ym)).isEqualTo(1);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void userReport_failedReplacementPreservesPreviousManifestAndItems() throws SQLException {
        YearMonth ym = YearMonth.of(2025, 8);
        Instant fetchedAt = Instant.parse("2025-09-01T10:00:00Z");
        UsageItem cached = new UsageItem("Copilot", "AI Credits", "cached-model", "credits", 10, 5, 5, 1);
        repository.save(report("org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(cached))), fetchedAt));

        // Reject one replacement item at the database, after the replacement transaction starts.
        try (Connection conn = pgDataSource.getConnection(); Statement statement = conn.createStatement()) {
            statement.executeUpdate(
                    "ALTER TABLE user_usage_items ADD CONSTRAINT chk_reject_model CHECK (model <> 'rejected-model')");
        }
        try {
            UsageItem valid = new UsageItem("Copilot", "AI Credits", "replacement", "credits", 20, 0, 20, 2);
            UsageItem invalid = new UsageItem("Copilot", "AI Credits", "rejected-model", "credits", 30, 0, 30, 3);
            MonthlyUsageReport replacement = report("org", "alice", ym,
                    List.of(new DailyUsage(ym.atDay(2), List.of(valid, invalid))), fetchedAt.plusSeconds(60));

            assertThatThrownBy(() -> repository.save(replacement))
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(SQLException.class);
        } finally {
            try (Connection conn = pgDataSource.getConnection(); Statement statement = conn.createStatement()) {
                statement.executeUpdate(
                        "ALTER TABLE user_usage_items DROP CONSTRAINT IF EXISTS chk_reject_model");
            }
        }

        MonthlyUsageReport loaded = repository.findByOrgAndUserAndMonth("org", "alice", ym);
        assertThat(loaded.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(loaded.getFetchedAt()).isEqualTo(fetchedAt);
        assertThat(loaded.getDailyUsages()).singleElement().satisfies(day -> {
            assertThat(day.getDate()).isEqualTo(ym.atDay(1));
            assertThat(day.getItems()).containsExactly(cached);
        });
        verifyNoInteractions(apiRepository);
    }

    @Test
    void userReport_replacingOneKeyPreservesOtherOrgsUsersAndMonths() throws SQLException {
        YearMonth ym = YearMonth.of(2025, 8);
        Instant fetchedAt = Instant.parse("2025-09-01T10:00:00Z");
        UsageItem cached = new UsageItem("Copilot", "AI Credits", "cached-model", "credits", 10, 5, 5, 1);
        List<MonthlyUsageReport> neighbors = List.of(
                report("other-org", "alice", ym,
                        List.of(new DailyUsage(ym.atDay(1), List.of(cached))), fetchedAt),
                report("org", "bob", ym,
                        List.of(new DailyUsage(ym.atDay(1), List.of(cached))), fetchedAt),
                report("org", "alice", ym.minusMonths(1),
                        List.of(new DailyUsage(ym.minusMonths(1).atDay(1), List.of(cached))), fetchedAt));
        neighbors.forEach(repository::save);
        repository.save(report("org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(cached))), fetchedAt));

        MonthlyUsageReport emptyResult = repository.save(report("org", "alice", ym, List.of(), fetchedAt.plusSeconds(60)));

        assertThat(emptyResult.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(countRows("user_fetch_manifest", "org", "alice", ym)).isZero();
        assertThat(countRows("user_usage_items", "org", "alice", ym)).isZero();
        for (MonthlyUsageReport neighbor : neighbors) {
            MonthlyUsageReport loaded = repository.findByOrgAndUserAndMonth(
                    neighbor.getOrg(), neighbor.getLogin(), neighbor.getYearMonth());
            assertThat(loaded.getFetchedAt()).isEqualTo(fetchedAt);
            assertThat(loaded.getDailyUsages()).singleElement()
                    .satisfies(day -> assertThat(day.getItems()).containsExactly(cached));
        }
        verifyNoInteractions(apiRepository);
    }

    @Test
    void unavailableDatabaseFailsClosedForAllHistoricalReads(@Mock DataSource unavailable) throws SQLException {
        SQLException outage = new SQLException("Database connection unavailable", "08006");
        when(unavailable.getConnection()).thenThrow(outage);
        repository.dataSource = unavailable;
        YearMonth ym = YearMonth.of(2025, 8);

        assertThatThrownBy(() -> repository.findByOrgAndUserAndMonth("org", "alice", ym))
                .isInstanceOf(IllegalStateException.class)
                .hasCause(outage);
        assertThatThrownBy(() -> repository.findOrgCreditPoolUsage("org", ym))
                .isInstanceOf(IllegalStateException.class)
                .hasCause(outage);
        assertThatThrownBy(() -> repository.findOrgDailyUsage("org", ym))
                .isInstanceOf(IllegalStateException.class)
                .hasCause(outage);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void userReport_cacheMissFetchesFromApiAndPersists() {
        YearMonth ym = YearMonth.of(2025, 7);
        Instant fetchedAt = Instant.parse("2025-08-01T00:00:00Z");
        UsageItem item = new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 15, 10, 5, 0.75);
        MonthlyUsageReport apiReport = report(
                "org", "carol", ym, List.of(new DailyUsage(ym.atDay(3), List.of(item))), fetchedAt);
        when(apiRepository.findByOrgAndUserAndMonth("org", "carol", ym)).thenReturn(apiReport);

        MonthlyUsageReport first = repository.findByOrgAndUserAndMonth("org", "carol", ym);
        MonthlyUsageReport second = repository.findByOrgAndUserAndMonth("org", "carol", ym);

        assertThat(first.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(second.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(second.getDailyUsages()).hasSize(1);
        assertThat(second.getDailyUsages().get(0).getItems()).containsExactly(item);
        verify(apiRepository, times(1)).findByOrgAndUserAndMonth("org", "carol", ym);
    }

    @Test
    void orgPool_roundTripWithAdditionalBudget_neverPersistsCapacity() {
        YearMonth ym = YearMonth.of(2025, 6);
        Instant fetchedAt = Instant.parse("2025-07-01T09:15:30.654321Z");
        OrgCreditPoolOverview toSave = overview(
                "My-Org", ym,
                new BigDecimal("1234.5678"),
                new BigDecimal("1000.1234"),
                new BigDecimal("234.4444"),
                new BigDecimal("45.67"),
                new BigDecimal("5000.00"), // must never be persisted
                new BigDecimal("1500.00"),
                true,
                fetchedAt);

        repository.save(toSave);
        OrgCreditPoolOverview loaded = repository.findOrgCreditPoolUsage("my-org", ym);

        assertThat(loaded.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(loaded.getOrg()).isEqualTo("my-org");
        assertThat(loaded.getYearMonth()).isEqualTo(ym);
        assertThat(loaded.getTotalGrossQuantity()).isEqualByComparingTo("1234.5678");
        assertThat(loaded.getTotalDiscountQuantity()).isEqualByComparingTo("1000.1234");
        assertThat(loaded.getTotalNetQuantity()).isEqualByComparingTo("234.4444");
        assertThat(loaded.getTotalNetAmount()).isEqualByComparingTo("45.67");
        assertThat(loaded.getTotalPoolCapacity()).isNull();
        assertThat(loaded.isPoolCapacityAvailable()).isFalse();
        assertThat(loaded.getAdditionalBudgetCredits()).isEqualByComparingTo("1500.00");
        assertThat(loaded.isPreventFurtherUsage()).isTrue();
        assertThat(loaded.getFetchedAt()).isEqualTo(fetchedAt);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void orgPool_roundTripWithoutAdditionalBudget_preservesNull() {
        YearMonth ym = YearMonth.of(2025, 5);
        Instant fetchedAt = Instant.parse("2025-06-01T00:00:00Z");
        OrgCreditPoolOverview toSave = overview(
                "org", ym,
                new BigDecimal("10.5"),
                new BigDecimal("5.0"),
                new BigDecimal("5.5"),
                new BigDecimal("1.1"),
                null,
                null,
                false,
                fetchedAt);

        repository.save(toSave);
        OrgCreditPoolOverview loaded = repository.findOrgCreditPoolUsage("org", ym);

        assertThat(loaded.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(loaded.getAdditionalBudgetCredits()).isNull();
        assertThat(loaded.isAdditionalBudgetSet()).isFalse();
        assertThat(loaded.isPreventFurtherUsage()).isFalse();
        assertThat(loaded.getTotalPoolCapacity()).isNull();
        verifyNoInteractions(apiRepository);
    }

    @Test
    void orgPool_cacheMissFetchesFromApiPersistsAndSubsequentSaveOverwrites() {
        YearMonth ym = YearMonth.of(2025, 4);
        Instant firstFetched = Instant.parse("2025-05-01T00:00:00Z");
        OrgCreditPoolOverview apiOverview = overview(
                "Org", ym,
                new BigDecimal("100"),
                new BigDecimal("80"),
                new BigDecimal("20"),
                new BigDecimal("4"),
                null,
                new BigDecimal("500"),
                false,
                firstFetched);
        when(apiRepository.findOrgCreditPoolUsage("Org", ym)).thenReturn(apiOverview);

        OrgCreditPoolOverview first = repository.findOrgCreditPoolUsage("Org", ym);
        OrgCreditPoolOverview second = repository.findOrgCreditPoolUsage("org", ym);

        assertThat(first.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(second.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(second.getTotalGrossQuantity()).isEqualByComparingTo("100");
        assertThat(second.getAdditionalBudgetCredits()).isEqualByComparingTo("500");
        verify(apiRepository, times(1)).findOrgCreditPoolUsage("Org", ym);

        Instant secondFetched = Instant.parse("2025-05-02T00:00:00Z");
        repository.save(overview(
                "org", ym,
                new BigDecimal("250"),
                new BigDecimal("150"),
                new BigDecimal("100"),
                new BigDecimal("20"),
                null,
                null,
                true,
                secondFetched));

        OrgCreditPoolOverview overwritten = repository.findOrgCreditPoolUsage("ORG", ym);
        assertThat(overwritten.getTotalGrossQuantity()).isEqualByComparingTo("250");
        assertThat(overwritten.getAdditionalBudgetCredits()).isNull();
        assertThat(overwritten.isPreventFurtherUsage()).isTrue();
        assertThat(overwritten.getFetchedAt()).isEqualTo(secondFetched);
    }

    @Test
    void userReport_olderSnapshotDoesNotOverwriteNewerCache_equalOrNewerDoes() {
        YearMonth ym = YearMonth.of(2025, 8);
        Instant t1 = Instant.parse("2025-09-01T10:00:00Z");
        Instant t2 = Instant.parse("2025-09-02T10:00:00Z");
        Instant t3 = Instant.parse("2025-09-03T10:00:00Z");

        UsageItem newerItem = new UsageItem("Copilot", "AI Credits", "newer", "credits", 20, 8, 12, 2.5);
        UsageItem staleItem = new UsageItem("Copilot", "AI Credits", "stale", "credits", 1, 1, 0, 0.0);
        UsageItem equalTsItem = new UsageItem("Copilot", "AI Credits", "equal-ts", "credits", 30, 10, 20, 3.0);
        UsageItem newestItem = new UsageItem("Copilot", "AI Credits", "newest", "credits", 40, 10, 30, 4.0);

        MonthlyUsageReport savedNewer = repository.save(report(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(2), List.of(newerItem))), t2));
        assertThat(savedNewer.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(savedNewer.getFetchedAt()).isEqualTo(t2);

        // Strictly older snapshot must be ignored and return the stored newer DATABASE snapshot
        MonthlyUsageReport staleResult = repository.save(report(
                "Org", "Alice", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(staleItem))), t1));
        assertThat(staleResult.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(staleResult.getOrg()).isEqualTo("Org");
        assertThat(staleResult.getLogin()).isEqualTo("Alice");
        assertThat(staleResult.getFetchedAt()).isEqualTo(t2);
        assertThat(staleResult.getDailyUsages()).hasSize(1);
        assertThat(staleResult.getDailyUsages().get(0).getDate()).isEqualTo(ym.atDay(2));
        assertThat(staleResult.getDailyUsages().get(0).getItems()).containsExactly(newerItem);

        MonthlyUsageReport afterStale = repository.findByOrgAndUserAndMonth("org", "alice", ym);
        assertThat(afterStale.getFetchedAt()).isEqualTo(t2);
        assertThat(afterStale.getDailyUsages()).hasSize(1);
        assertThat(afterStale.getDailyUsages().get(0).getDate()).isEqualTo(ym.atDay(2));
        assertThat(afterStale.getDailyUsages().get(0).getItems()).containsExactly(newerItem);

        // Equal timestamp updates and returns incoming snapshot
        MonthlyUsageReport equalResult = repository.save(report(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(3), List.of(equalTsItem))), t2));
        assertThat(equalResult.getDataSource()).isEqualTo(UsageDataSource.API);

        MonthlyUsageReport afterEqual = repository.findByOrgAndUserAndMonth("org", "alice", ym);
        assertThat(afterEqual.getFetchedAt()).isEqualTo(t2);
        assertThat(afterEqual.getDailyUsages().get(0).getItems()).containsExactly(equalTsItem);

        // Newer timestamp updates and returns incoming snapshot
        MonthlyUsageReport newerResult = repository.save(report(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(4), List.of(newestItem))), t3));
        assertThat(newerResult.getDataSource()).isEqualTo(UsageDataSource.API);

        MonthlyUsageReport afterNewer = repository.findByOrgAndUserAndMonth("org", "alice", ym);
        assertThat(afterNewer.getFetchedAt()).isEqualTo(t3);
        assertThat(afterNewer.getDailyUsages().get(0).getItems()).containsExactly(newestItem);
    }

    @Test
    void orgPool_olderSnapshotDoesNotOverwriteNewerCache_equalOrNewerDoes() {
        YearMonth ym = YearMonth.of(2025, 4);
        Instant t1 = Instant.parse("2025-05-01T00:00:00Z");
        Instant t2 = Instant.parse("2025-05-02T00:00:00Z");
        Instant t3 = Instant.parse("2025-05-03T00:00:00Z");

        OrgCreditPoolOverview savedNewer = repository.save(overview(
                "org", ym,
                new BigDecimal("200"), new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("20"),
                null, new BigDecimal("500"), true, t2));
        assertThat(savedNewer.getDataSource()).isEqualTo(UsageDataSource.API);

        // Strictly older snapshot must be ignored and return stored newer DATABASE snapshot
        OrgCreditPoolOverview staleResult = repository.save(overview(
                "Org", ym,
                new BigDecimal("10"), new BigDecimal("5"), new BigDecimal("5"), new BigDecimal("1"),
                null, null, false, t1));
        assertThat(staleResult.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(staleResult.getOrg()).isEqualTo("Org");
        assertThat(staleResult.getFetchedAt()).isEqualTo(t2);
        assertThat(staleResult.getTotalGrossQuantity()).isEqualByComparingTo("200");
        assertThat(staleResult.getAdditionalBudgetCredits()).isEqualByComparingTo("500");
        assertThat(staleResult.isPreventFurtherUsage()).isTrue();

        OrgCreditPoolOverview afterStale = repository.findOrgCreditPoolUsage("org", ym);
        assertThat(afterStale.getFetchedAt()).isEqualTo(t2);
        assertThat(afterStale.getTotalGrossQuantity()).isEqualByComparingTo("200");
        assertThat(afterStale.getAdditionalBudgetCredits()).isEqualByComparingTo("500");
        assertThat(afterStale.isPreventFurtherUsage()).isTrue();

        // Equal timestamp updates
        OrgCreditPoolOverview equalResult = repository.save(overview(
                "org", ym,
                new BigDecimal("220"), new BigDecimal("110"), new BigDecimal("110"), new BigDecimal("22"),
                null, new BigDecimal("600"), false, t2));
        assertThat(equalResult.getDataSource()).isEqualTo(UsageDataSource.API);

        OrgCreditPoolOverview afterEqual = repository.findOrgCreditPoolUsage("org", ym);
        assertThat(afterEqual.getFetchedAt()).isEqualTo(t2);
        assertThat(afterEqual.getTotalGrossQuantity()).isEqualByComparingTo("220");
        assertThat(afterEqual.getAdditionalBudgetCredits()).isEqualByComparingTo("600");
        assertThat(afterEqual.isPreventFurtherUsage()).isFalse();

        // Newer timestamp updates
        OrgCreditPoolOverview newerResult = repository.save(overview(
                "org", ym,
                new BigDecimal("300"), new BigDecimal("150"), new BigDecimal("150"), new BigDecimal("30"),
                null, null, true, t3));
        assertThat(newerResult.getDataSource()).isEqualTo(UsageDataSource.API);

        OrgCreditPoolOverview afterNewer = repository.findOrgCreditPoolUsage("org", ym);
        assertThat(afterNewer.getFetchedAt()).isEqualTo(t3);
        assertThat(afterNewer.getTotalGrossQuantity()).isEqualByComparingTo("300");
        assertThat(afterNewer.getAdditionalBudgetCredits()).isNull();
        assertThat(afterNewer.isPreventFurtherUsage()).isTrue();
    }

    @Test
    void userReport_saveRetriesOnUniqueViolationAndReturnsWinningNewerSnapshot() {
        YearMonth ym = YearMonth.of(2025, 3);
        Instant older = Instant.parse("2025-04-01T00:00:00Z");
        Instant newer = Instant.parse("2025-04-02T00:00:00Z");
        UsageItem competingItem = new UsageItem("Copilot", "AI Credits", "winner", "credits", 50, 20, 30, 5.0);
        UsageItem losingItem = new UsageItem("Copilot", "AI Credits", "loser", "credits", 1, 0, 1, 0.25);

        AtomicBoolean injected = new AtomicBoolean(false);
        repository.dataSource = injectBeforeFirstInsert("INSERT INTO user_fetch_manifest", injected, () -> {
            DatabaseUsageRepository competitor = new DatabaseUsageRepository();
            competitor.dataSource = pgDataSource;
            competitor.save(report(
                    "org", "alice", ym,
                    List.of(new DailyUsage(ym.atDay(10), List.of(competingItem))), newer));
        });

        MonthlyUsageReport result = repository.save(report(
                "Org", "Alice", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(losingItem))), older));

        assertThat(injected.get()).isTrue();
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(result.getOrg()).isEqualTo("Org");
        assertThat(result.getLogin()).isEqualTo("Alice");
        assertThat(result.getFetchedAt()).isEqualTo(newer);
        assertThat(result.getDailyUsages()).hasSize(1);
        assertThat(result.getDailyUsages().get(0).getItems()).containsExactly(competingItem);
    }

    @Test
    void userReport_saveRetriesOnUniqueViolationAndOverwritesOlderCompetitor() {
        YearMonth ym = YearMonth.of(2025, 2);
        Instant older = Instant.parse("2025-03-01T00:00:00Z");
        Instant newer = Instant.parse("2025-03-02T00:00:00Z");
        UsageItem competingItem = new UsageItem("Copilot", "AI Credits", "older", "credits", 1, 0, 1, 0.25);
        UsageItem winningItem = new UsageItem("Copilot", "AI Credits", "newer", "credits", 50, 20, 30, 5.0);

        AtomicBoolean injected = new AtomicBoolean(false);
        repository.dataSource = injectBeforeFirstInsert("INSERT INTO user_fetch_manifest", injected, () -> {
            DatabaseUsageRepository competitor = new DatabaseUsageRepository();
            competitor.dataSource = pgDataSource;
            competitor.save(report(
                    "org", "alice", ym,
                    List.of(new DailyUsage(ym.atDay(1), List.of(competingItem))), older));
        });

        MonthlyUsageReport incoming = report(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(10), List.of(winningItem))), newer);
        MonthlyUsageReport result = repository.save(incoming);

        assertThat(injected.get()).isTrue();
        assertThat(result).isSameAs(incoming);
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);

        MonthlyUsageReport stored = repository.findByOrgAndUserAndMonth("org", "alice", ym);
        assertThat(stored.getFetchedAt()).isEqualTo(newer);
        assertThat(stored.getDailyUsages().get(0).getItems()).containsExactly(winningItem);
    }

    @Test
    void orgPool_saveRetriesOnUniqueViolationAndReturnsWinningNewerSnapshot() {
        YearMonth ym = YearMonth.of(2025, 1);
        Instant older = Instant.parse("2025-02-01T00:00:00Z");
        Instant newer = Instant.parse("2025-02-02T00:00:00Z");

        AtomicBoolean injected = new AtomicBoolean(false);
        repository.dataSource = injectBeforeFirstInsert("INSERT INTO org_pool_usage", injected, () -> {
            DatabaseUsageRepository competitor = new DatabaseUsageRepository();
            competitor.dataSource = pgDataSource;
            competitor.save(overview(
                    "org", ym,
                    new BigDecimal("400"), new BigDecimal("200"), new BigDecimal("200"), new BigDecimal("40"),
                    null, new BigDecimal("1000"), true, newer));
        });

        OrgCreditPoolOverview result = repository.save(overview(
                "Org", ym,
                new BigDecimal("10"), new BigDecimal("5"), new BigDecimal("5"), new BigDecimal("1"),
                null, null, false, older));

        assertThat(injected.get()).isTrue();
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(result.getOrg()).isEqualTo("Org");
        assertThat(result.getFetchedAt()).isEqualTo(newer);
        assertThat(result.getTotalGrossQuantity()).isEqualByComparingTo("400");
        assertThat(result.getAdditionalBudgetCredits()).isEqualByComparingTo("1000");
        assertThat(result.isPreventFurtherUsage()).isTrue();
    }

    @Test
    void orgPool_saveRetriesOnUniqueViolationAndOverwritesOlderCompetitor() {
        YearMonth ym = YearMonth.of(2024, 12);
        Instant older = Instant.parse("2025-01-01T00:00:00Z");
        Instant newer = Instant.parse("2025-01-02T00:00:00Z");

        AtomicBoolean injected = new AtomicBoolean(false);
        repository.dataSource = injectBeforeFirstInsert("INSERT INTO org_pool_usage", injected, () -> {
            DatabaseUsageRepository competitor = new DatabaseUsageRepository();
            competitor.dataSource = pgDataSource;
            competitor.save(overview(
                    "org", ym,
                    new BigDecimal("10"), new BigDecimal("5"), new BigDecimal("5"), new BigDecimal("1"),
                    null, null, false, older));
        });

        OrgCreditPoolOverview incoming = overview(
                "org", ym,
                new BigDecimal("400"), new BigDecimal("200"), new BigDecimal("200"), new BigDecimal("40"),
                null, new BigDecimal("1000"), true, newer);
        OrgCreditPoolOverview result = repository.save(incoming);

        assertThat(injected.get()).isTrue();
        assertThat(result).isSameAs(incoming);
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);

        OrgCreditPoolOverview stored = repository.findOrgCreditPoolUsage("org", ym);
        assertThat(stored.getFetchedAt()).isEqualTo(newer);
        assertThat(stored.getTotalGrossQuantity()).isEqualByComparingTo("400");
        assertThat(stored.getAdditionalBudgetCredits()).isEqualByComparingTo("1000");
        assertThat(stored.isPreventFurtherUsage()).isTrue();
    }

    @Test
    void orgDaily_roundTrip_preservesItemsOrderCoverageAndFetchedAt() {
        YearMonth ym = YearMonth.of(2025, 11);
        Instant fetchedAt = Instant.parse("2026-01-10T12:34:56.123456Z");
        UsageItem item1 = new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 10.5, 5.25, 5.25, 1.25);
        UsageItem item2 = new UsageItem("Copilot", "AI Credits", "claude-3.5", "credits", 2.0, 0.0, 2.0, 0.5);
        UsageItem day2Item = new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 4.0, 4.0, 0.0, 0.0);

        MonthlyUsageReport toSave = report(
                "My-Org", "", ym,
                List.of(
                        new DailyUsage(LocalDate.of(2025, 11, 2), List.of(day2Item)),
                        new DailyUsage(LocalDate.of(2025, 11, 1), List.of(item1, item2))),
                fetchedAt);

        repository.saveOrgDailyUsage(toSave);
        MonthlyUsageReport loaded = repository.findOrgDailyUsage("my-org", ym);

        assertThat(loaded.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(loaded.getOrg()).isEqualTo("my-org");
        assertThat(loaded.getLogin()).isEmpty();
        assertThat(loaded.getYearMonth()).isEqualTo(ym);
        assertThat(loaded.getCoverageEndDate()).isEqualTo(ym.atEndOfMonth());
        assertThat(loaded.getFetchedAt()).isEqualTo(fetchedAt);
        assertThat(loaded.getDailyUsages()).hasSize(2);
        assertThat(loaded.getDailyUsages().get(0).getDate()).isEqualTo(LocalDate.of(2025, 11, 1));
        assertThat(loaded.getDailyUsages().get(0).getItems()).containsExactly(item1, item2);
        assertThat(loaded.getDailyUsages().get(1).getDate()).isEqualTo(LocalDate.of(2025, 11, 2));
        assertThat(loaded.getDailyUsages().get(1).getItems()).containsExactly(day2Item);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void orgDaily_emptyMonthManifestHit_doesNotRequeryApi() {
        YearMonth ym = YearMonth.of(2025, 10);
        Instant fetchedAt = Instant.parse("2025-11-05T08:00:00Z");
        MonthlyUsageReport emptyApiReport = report("my-org", "", ym, List.of(), fetchedAt);
        when(apiRepository.findOrgDailyUsage("my-org", ym)).thenReturn(emptyApiReport);

        MonthlyUsageReport first = repository.findOrgDailyUsage("my-org", ym);
        MonthlyUsageReport second = repository.findOrgDailyUsage("my-org", ym);

        assertThat(first.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(first.isEmpty()).isTrue();
        assertThat(second.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(second.isEmpty()).isTrue();
        assertThat(second.getLogin()).isEmpty();
        assertThat(second.getCoverageEndDate()).isEqualTo(ym.atEndOfMonth());
        assertThat(second.getFetchedAt()).isEqualTo(fetchedAt);
        verify(apiRepository, times(1)).findOrgDailyUsage("my-org", ym);
    }

    @Test
    void orgDaily_cacheMissFetchesFromApiAndPersists() {
        YearMonth ym = YearMonth.of(2025, 7);
        Instant fetchedAt = Instant.parse("2025-08-01T00:00:00Z");
        UsageItem item = new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 15, 10, 5, 0.75);
        MonthlyUsageReport apiReport = report(
                "Org", "", ym, List.of(new DailyUsage(ym.atDay(3), List.of(item))), fetchedAt);
        when(apiRepository.findOrgDailyUsage("Org", ym)).thenReturn(apiReport);

        MonthlyUsageReport first = repository.findOrgDailyUsage("Org", ym);
        MonthlyUsageReport second = repository.findOrgDailyUsage("org", ym);

        assertThat(first.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(second.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(second.getOrg()).isEqualTo("org");
        assertThat(second.getLogin()).isEmpty();
        assertThat(second.getDailyUsages()).singleElement()
                .satisfies(day -> assertThat(day.getItems()).containsExactly(item));
        verify(apiRepository, times(1)).findOrgDailyUsage("Org", ym);
    }

    @Test
    void orgDaily_olderSnapshotDoesNotOverwriteNewerCache_equalOrNewerDoes() {
        YearMonth ym = YearMonth.of(2025, 8);
        Instant t1 = Instant.parse("2025-09-01T10:00:00Z");
        Instant t2 = Instant.parse("2025-09-02T10:00:00Z");
        Instant t3 = Instant.parse("2025-09-03T10:00:00Z");

        UsageItem newerItem = new UsageItem("Copilot", "AI Credits", "newer", "credits", 20, 8, 12, 2.5);
        UsageItem staleItem = new UsageItem("Copilot", "AI Credits", "stale", "credits", 1, 1, 0, 0.0);
        UsageItem equalTsItem = new UsageItem("Copilot", "AI Credits", "equal-ts", "credits", 30, 10, 20, 3.0);
        UsageItem newestItem = new UsageItem("Copilot", "AI Credits", "newest", "credits", 40, 10, 30, 4.0);

        MonthlyUsageReport savedNewer = repository.saveOrgDailyUsage(report(
                "org", "", ym,
                List.of(new DailyUsage(ym.atDay(2), List.of(newerItem))), t2));
        assertThat(savedNewer.getDataSource()).isEqualTo(UsageDataSource.API);

        MonthlyUsageReport staleResult = repository.saveOrgDailyUsage(report(
                "Org", "", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(staleItem))), t1));
        assertThat(staleResult.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(staleResult.getOrg()).isEqualTo("Org");
        assertThat(staleResult.getLogin()).isEmpty();
        assertThat(staleResult.getCoverageEndDate()).isEqualTo(ym.atEndOfMonth());
        assertThat(staleResult.getFetchedAt()).isEqualTo(t2);
        assertThat(staleResult.getDailyUsages().get(0).getItems()).containsExactly(newerItem);

        MonthlyUsageReport equalResult = repository.saveOrgDailyUsage(report(
                "org", "", ym,
                List.of(new DailyUsage(ym.atDay(3), List.of(equalTsItem))), t2));
        assertThat(equalResult.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(repository.findOrgDailyUsage("org", ym).getDailyUsages().get(0).getItems())
                .containsExactly(equalTsItem);

        MonthlyUsageReport newerResult = repository.saveOrgDailyUsage(report(
                "org", "", ym,
                List.of(new DailyUsage(ym.atDay(4), List.of(newestItem))), t3));
        assertThat(newerResult.getDataSource()).isEqualTo(UsageDataSource.API);
        MonthlyUsageReport afterNewer = repository.findOrgDailyUsage("org", ym);
        assertThat(afterNewer.getFetchedAt()).isEqualTo(t3);
        assertThat(afterNewer.getDailyUsages().get(0).getItems()).containsExactly(newestItem);
    }

    @Test
    void orgDaily_saveRetriesOnUniqueViolationAndReturnsWinningNewerSnapshot() {
        YearMonth ym = YearMonth.of(2025, 3);
        Instant older = Instant.parse("2025-04-01T00:00:00Z");
        Instant newer = Instant.parse("2025-04-02T00:00:00Z");
        UsageItem competingItem = new UsageItem("Copilot", "AI Credits", "winner", "credits", 50, 20, 30, 5.0);
        UsageItem losingItem = new UsageItem("Copilot", "AI Credits", "loser", "credits", 1, 0, 1, 0.25);

        AtomicBoolean injected = new AtomicBoolean(false);
        repository.dataSource = injectBeforeFirstInsert("INSERT INTO org_daily_fetch_manifest", injected, () -> {
            DatabaseUsageRepository competitor = new DatabaseUsageRepository();
            competitor.dataSource = pgDataSource;
            competitor.saveOrgDailyUsage(report(
                    "org", "", ym,
                    List.of(new DailyUsage(ym.atDay(10), List.of(competingItem))), newer));
        });

        MonthlyUsageReport result = repository.saveOrgDailyUsage(report(
                "Org", "", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(losingItem))), older));

        assertThat(injected.get()).isTrue();
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(result.getOrg()).isEqualTo("Org");
        assertThat(result.getLogin()).isEmpty();
        assertThat(result.getCoverageEndDate()).isEqualTo(ym.atEndOfMonth());
        assertThat(result.getFetchedAt()).isEqualTo(newer);
        assertThat(result.getDailyUsages().get(0).getItems()).containsExactly(competingItem);
    }

    @Test
    void orgDaily_saveRetriesOnUniqueViolationAndOverwritesOlderCompetitor() {
        YearMonth ym = YearMonth.of(2025, 2);
        Instant older = Instant.parse("2025-03-01T00:00:00Z");
        Instant newer = Instant.parse("2025-03-02T00:00:00Z");
        UsageItem competingItem = new UsageItem("Copilot", "AI Credits", "older", "credits", 1, 0, 1, 0.25);
        UsageItem winningItem = new UsageItem("Copilot", "AI Credits", "newer", "credits", 50, 20, 30, 5.0);

        AtomicBoolean injected = new AtomicBoolean(false);
        repository.dataSource = injectBeforeFirstInsert("INSERT INTO org_daily_fetch_manifest", injected, () -> {
            DatabaseUsageRepository competitor = new DatabaseUsageRepository();
            competitor.dataSource = pgDataSource;
            competitor.saveOrgDailyUsage(report(
                    "org", "", ym,
                    List.of(new DailyUsage(ym.atDay(1), List.of(competingItem))), older));
        });

        MonthlyUsageReport incoming = report(
                "org", "", ym,
                List.of(new DailyUsage(ym.atDay(10), List.of(winningItem))), newer);
        MonthlyUsageReport result = repository.saveOrgDailyUsage(incoming);

        assertThat(injected.get()).isTrue();
        assertThat(result).isSameAs(incoming);
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);

        MonthlyUsageReport stored = repository.findOrgDailyUsage("org", ym);
        assertThat(stored.getFetchedAt()).isEqualTo(newer);
        assertThat(stored.getDailyUsages().get(0).getItems()).containsExactly(winningItem);
    }

    @Test
    void orgDaily_failedReplacementPreservesPreviousManifestAndItems() throws SQLException {
        YearMonth ym = YearMonth.of(2025, 8);
        Instant fetchedAt = Instant.parse("2025-09-01T10:00:00Z");
        UsageItem cached = new UsageItem("Copilot", "AI Credits", "cached-model", "credits", 10, 5, 5, 1);
        repository.saveOrgDailyUsage(report("org", "", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(cached))), fetchedAt));

        try (Connection conn = pgDataSource.getConnection(); Statement statement = conn.createStatement()) {
            statement.executeUpdate(
                    "ALTER TABLE org_daily_usage_items ADD CONSTRAINT chk_reject_org_model CHECK (model <> 'rejected-model')");
        }
        try {
            UsageItem valid = new UsageItem("Copilot", "AI Credits", "replacement", "credits", 20, 0, 20, 2);
            UsageItem invalid = new UsageItem("Copilot", "AI Credits", "rejected-model", "credits", 30, 0, 30, 3);
            MonthlyUsageReport replacement = report("org", "", ym,
                    List.of(new DailyUsage(ym.atDay(2), List.of(valid, invalid))), fetchedAt.plusSeconds(60));

            assertThatThrownBy(() -> repository.saveOrgDailyUsage(replacement))
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(SQLException.class);
        } finally {
            try (Connection conn = pgDataSource.getConnection(); Statement statement = conn.createStatement()) {
                statement.executeUpdate(
                        "ALTER TABLE org_daily_usage_items DROP CONSTRAINT IF EXISTS chk_reject_org_model");
            }
        }

        MonthlyUsageReport loaded = repository.findOrgDailyUsage("org", ym);
        assertThat(loaded.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(loaded.getFetchedAt()).isEqualTo(fetchedAt);
        assertThat(loaded.getDailyUsages()).singleElement().satisfies(day -> {
            assertThat(day.getDate()).isEqualTo(ym.atDay(1));
            assertThat(day.getItems()).containsExactly(cached);
        });
        verifyNoInteractions(apiRepository);
    }

    private DataSource injectBeforeFirstInsert(String sqlPrefix, AtomicBoolean injected, Runnable competingCommit) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName()) && (args == null || args.length == 0)) {
                        Connection realConn = pgDataSource.getConnection();
                        return wrapConnection(realConn, sqlPrefix, injected, competingCommit);
                    }
                    return invokeUnwrapping(pgDataSource, method, args);
                });
    }

    private static Connection wrapConnection(Connection realConn,
                                             String sqlPrefix,
                                             AtomicBoolean injected,
                                             Runnable competingCommit) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())
                            && args != null
                            && args.length >= 1
                            && args[0] instanceof String sql
                            && sql.stripLeading().startsWith(sqlPrefix)
                            && injected.compareAndSet(false, true)) {
                        competingCommit.run();
                    }
                    return invokeUnwrapping(realConn, method, args);
                });
    }

    private static Object invokeUnwrapping(Object target,
                                           java.lang.reflect.Method method,
                                           Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ex) {
            throw ex.getTargetException();
        }
    }

    @Test
    void findCopilotBillingInfo_delegatesDirectlyToApi() {
        Optional<CopilotBillingInfo> expected = Optional.of(new CopilotBillingInfo(10, "business"));
        when(apiRepository.findCopilotBillingInfo("org")).thenReturn(expected);

        Optional<CopilotBillingInfo> actual = repository.findCopilotBillingInfo("org");

        assertThat(actual).isSameAs(expected);
        verify(apiRepository).findCopilotBillingInfo("org");
    }

    private static int countRows(String table, String org, String login, YearMonth yearMonth) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + table + " WHERE org = ? AND login = ? AND year_month = ?";
        try (Connection conn = pgDataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, org);
            ps.setString(2, login);
            ps.setString(3, yearMonth.toString());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static MonthlyUsageReport report(String org,
                                             String login,
                                             YearMonth yearMonth,
                                             List<DailyUsage> dailyUsages,
                                             Instant fetchedAt) {
        return new MonthlyUsageReport(
                org, login, yearMonth, dailyUsages, fetchedAt,
                yearMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.API);
    }

    private static OrgCreditPoolOverview overview(String org,
                                                  YearMonth yearMonth,
                                                  BigDecimal totalGrossQuantity,
                                                  BigDecimal totalDiscountQuantity,
                                                  BigDecimal totalNetQuantity,
                                                  BigDecimal totalNetAmount,
                                                  BigDecimal totalPoolCapacity,
                                                  BigDecimal additionalBudgetCredits,
                                                  boolean preventFurtherUsage,
                                                  Instant fetchedAt) {
        return new OrgCreditPoolOverview(
                org, yearMonth, totalGrossQuantity, totalDiscountQuantity,
                totalNetQuantity, totalNetAmount, totalPoolCapacity,
                additionalBudgetCredits, preventFurtherUsage, fetchedAt, UsageDataSource.API);
    }
}
