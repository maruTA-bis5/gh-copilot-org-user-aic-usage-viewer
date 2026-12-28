package io.github.marutabis5.copilotviewer.infrastructure.database;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import io.github.marutabis5.copilotviewer.infrastructure.github.GitHubApiUsageRepository;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DatabaseUsageRepositoryTest {

    @Mock
    GitHubApiUsageRepository apiRepository;

    private DatabaseUsageRepository repository;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:test_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        Flyway.configure()
                .dataSource(dataSource)
                .load()
                .migrate();

        repository = new DatabaseUsageRepository();
        repository.dataSource = dataSource;
        repository.apiRepository = apiRepository;
    }

    @Test
    void userReport_roundTrip_preservesItemsOrderAndFetchedAt() {
        YearMonth ym = YearMonth.of(2025, 11);
        Instant fetchedAt = Instant.parse("2026-01-10T12:34:56.123456Z");
        UsageItem item1 = new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 10.5, 5.25, 5.25, 1.25);
        UsageItem item2 = new UsageItem("Copilot", "AI Credits", "claude-3.5", "credits", 2.0, 0.0, 2.0, 0.5);
        UsageItem day2Item = new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 4.0, 4.0, 0.0, 0.0);

        MonthlyUsageReport toSave = new MonthlyUsageReport(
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
        assertThat(loaded.getFetchedAt()).isEqualTo(fetchedAt);
        assertThat(loaded.getDailyUsages()).hasSize(2);
        assertThat(loaded.getDailyUsages().get(0).getDate()).isEqualTo(LocalDate.of(2025, 11, 1));
        assertThat(loaded.getDailyUsages().get(0).getItems()).containsExactly(item1, item2);
        assertThat(loaded.getDailyUsages().get(1).getDate()).isEqualTo(LocalDate.of(2025, 11, 2));
        assertThat(loaded.getDailyUsages().get(1).getItems()).containsExactly(day2Item);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void userReport_emptyMonthManifestHit_doesNotRequeryApi() {
        YearMonth ym = YearMonth.of(2025, 10);
        Instant fetchedAt = Instant.parse("2025-11-05T08:00:00Z");
        MonthlyUsageReport emptyApiReport = new MonthlyUsageReport(
                "my-org", "bob", ym, List.of(), fetchedAt);
        when(apiRepository.findByOrgAndUserAndMonth("my-org", "bob", ym))
                .thenReturn(emptyApiReport);

        MonthlyUsageReport first = repository.findByOrgAndUserAndMonth("my-org", "bob", ym);
        MonthlyUsageReport second = repository.findByOrgAndUserAndMonth("my-org", "bob", ym);

        assertThat(first.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(first.isEmpty()).isTrue();
        assertThat(second.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(second.isEmpty()).isTrue();
        assertThat(second.getFetchedAt()).isEqualTo(fetchedAt);
        verify(apiRepository, times(1)).findByOrgAndUserAndMonth("my-org", "bob", ym);
    }

    @Test
    void userReport_cacheKeysAreCaseInsensitive() {
        YearMonth ym = YearMonth.of(2025, 9);
        Instant fetchedAt = Instant.parse("2025-10-01T00:00:00Z");
        MonthlyUsageReport saved = new MonthlyUsageReport(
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
    void userReport_saveOverwritesExistingItemsAndManifest() {
        YearMonth ym = YearMonth.of(2025, 8);
        Instant firstFetched = Instant.parse("2025-09-01T10:00:00Z");
        Instant secondFetched = Instant.parse("2025-09-02T11:00:00Z");

        repository.save(new MonthlyUsageReport(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(
                        new UsageItem("Copilot", "AI Credits", "old-model", "credits", 10, 5, 5, 1.0)))),
                firstFetched));

        UsageItem updatedItem = new UsageItem("Copilot", "AI Credits", "new-model", "credits", 20, 8, 12, 2.5);
        repository.save(new MonthlyUsageReport(
                "ORG", "ALICE", ym,
                List.of(new DailyUsage(ym.atDay(5), List.of(updatedItem))),
                secondFetched));

        MonthlyUsageReport loaded = repository.findByOrgAndUserAndMonth("org", "alice", ym);

        assertThat(loaded.getFetchedAt()).isEqualTo(secondFetched);
        assertThat(loaded.getDailyUsages()).hasSize(1);
        assertThat(loaded.getDailyUsages().get(0).getDate()).isEqualTo(ym.atDay(5));
        assertThat(loaded.getDailyUsages().get(0).getItems()).containsExactly(updatedItem);

        // Overwriting with an empty report clears items while keeping the manifest entry
        Instant thirdFetched = Instant.parse("2025-09-03T12:00:00Z");
        repository.save(new MonthlyUsageReport("org", "alice", ym, List.of(), thirdFetched));
        MonthlyUsageReport cleared = repository.findByOrgAndUserAndMonth("org", "alice", ym);

        assertThat(cleared.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(cleared.isEmpty()).isTrue();
        assertThat(cleared.getFetchedAt()).isEqualTo(thirdFetched);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void userReport_cacheMissFetchesFromApiAndPersists() {
        YearMonth ym = YearMonth.of(2025, 7);
        Instant fetchedAt = Instant.parse("2025-08-01T00:00:00Z");
        UsageItem item = new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 15, 10, 5, 0.75);
        MonthlyUsageReport apiReport = new MonthlyUsageReport(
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
        OrgCreditPoolOverview toSave = new OrgCreditPoolOverview(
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
        OrgCreditPoolOverview toSave = new OrgCreditPoolOverview(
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
        OrgCreditPoolOverview apiOverview = new OrgCreditPoolOverview(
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
        repository.save(new OrgCreditPoolOverview(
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

        repository.save(new MonthlyUsageReport(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(2), List.of(newerItem))), t2));

        // Strictly older snapshot must be ignored (neither manifest nor items change)
        repository.save(new MonthlyUsageReport(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(1), List.of(staleItem))), t1));

        MonthlyUsageReport afterStale = repository.findByOrgAndUserAndMonth("org", "alice", ym);
        assertThat(afterStale.getFetchedAt()).isEqualTo(t2);
        assertThat(afterStale.getDailyUsages()).hasSize(1);
        assertThat(afterStale.getDailyUsages().get(0).getDate()).isEqualTo(ym.atDay(2));
        assertThat(afterStale.getDailyUsages().get(0).getItems()).containsExactly(newerItem);

        // Equal timestamp updates
        repository.save(new MonthlyUsageReport(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(3), List.of(equalTsItem))), t2));

        MonthlyUsageReport afterEqual = repository.findByOrgAndUserAndMonth("org", "alice", ym);
        assertThat(afterEqual.getFetchedAt()).isEqualTo(t2);
        assertThat(afterEqual.getDailyUsages().get(0).getItems()).containsExactly(equalTsItem);

        // Newer timestamp updates
        repository.save(new MonthlyUsageReport(
                "org", "alice", ym,
                List.of(new DailyUsage(ym.atDay(4), List.of(newestItem))), t3));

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

        repository.save(new OrgCreditPoolOverview(
                "org", ym,
                new BigDecimal("200"), new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("20"),
                null, new BigDecimal("500"), true, t2));

        // Strictly older snapshot must be ignored
        repository.save(new OrgCreditPoolOverview(
                "org", ym,
                new BigDecimal("10"), new BigDecimal("5"), new BigDecimal("5"), new BigDecimal("1"),
                null, null, false, t1));

        OrgCreditPoolOverview afterStale = repository.findOrgCreditPoolUsage("org", ym);
        assertThat(afterStale.getFetchedAt()).isEqualTo(t2);
        assertThat(afterStale.getTotalGrossQuantity()).isEqualByComparingTo("200");
        assertThat(afterStale.getAdditionalBudgetCredits()).isEqualByComparingTo("500");
        assertThat(afterStale.isPreventFurtherUsage()).isTrue();

        // Equal timestamp updates
        repository.save(new OrgCreditPoolOverview(
                "org", ym,
                new BigDecimal("220"), new BigDecimal("110"), new BigDecimal("110"), new BigDecimal("22"),
                null, new BigDecimal("600"), false, t2));

        OrgCreditPoolOverview afterEqual = repository.findOrgCreditPoolUsage("org", ym);
        assertThat(afterEqual.getFetchedAt()).isEqualTo(t2);
        assertThat(afterEqual.getTotalGrossQuantity()).isEqualByComparingTo("220");
        assertThat(afterEqual.getAdditionalBudgetCredits()).isEqualByComparingTo("600");
        assertThat(afterEqual.isPreventFurtherUsage()).isFalse();

        // Newer timestamp updates
        repository.save(new OrgCreditPoolOverview(
                "org", ym,
                new BigDecimal("300"), new BigDecimal("150"), new BigDecimal("150"), new BigDecimal("30"),
                null, null, true, t3));

        OrgCreditPoolOverview afterNewer = repository.findOrgCreditPoolUsage("org", ym);
        assertThat(afterNewer.getFetchedAt()).isEqualTo(t3);
        assertThat(afterNewer.getTotalGrossQuantity()).isEqualByComparingTo("300");
        assertThat(afterNewer.getAdditionalBudgetCredits()).isNull();
        assertThat(afterNewer.isPreventFurtherUsage()).isTrue();
    }

    @Test
    void findCopilotBillingInfo_delegatesDirectlyToApi() {
        Optional<CopilotBillingInfo> expected = Optional.of(new CopilotBillingInfo(10, "business"));
        when(apiRepository.findCopilotBillingInfo("org")).thenReturn(expected);

        Optional<CopilotBillingInfo> actual = repository.findCopilotBillingInfo("org");

        assertThat(actual).isSameAs(expected);
        verify(apiRepository).findCopilotBillingInfo("org");
    }
}
