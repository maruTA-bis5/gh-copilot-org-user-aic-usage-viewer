package io.github.marutabis5.copilotviewer.domain.model;

import java.io.Serializable;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Objects;

/**
 * Organisation-wide AI credit pool overview for a given calendar month.
 *
 * <p>{@link #getRemainingPool()} is derived as
 * {@code totalPoolCapacity - totalDiscountQuantity}.</p>
 *
 * <p>{@link #getUsageRatePercent()} is derived as
 * {@code (totalDiscountQuantity / totalPoolCapacity) * 100}.</p>
 *
 * <p>When pool capacity is unavailable, both derived values are unavailable.</p>
 */
public final class OrgCreditPoolOverview implements Serializable {

    private static final long serialVersionUID = 1L;

    private final String org;
    private final YearMonth yearMonth;
    private final BigDecimal totalGrossQuantity;
    private final BigDecimal totalDiscountQuantity;
    private final BigDecimal totalNetQuantity;
    private final BigDecimal totalNetAmount;
    private final BigDecimal totalPoolCapacity;
    private final BigDecimal additionalBudgetCredits;
    private final boolean preventFurtherUsage;
    private final BigDecimal remainingPool;
    private final BigDecimal usageRatePercent;
    private final BigDecimal additionalCreditsUsedWithinBudget;
    private final BigDecimal additionalBudgetUsageRatePercent;
    private final BigDecimal remainingAdditionalCredits;
    private final BigDecimal creditBudgetOverage;
    private final Instant fetchedAt;
    private final UsageDataSource dataSource;

    /**
     * Creates an overview and derives its included-pool and additional-budget metrics.
     *
     * @param org organization name
     * @param yearMonth month covered by the overview
     * @param totalGrossQuantity total gross credit quantity
     * @param totalDiscountQuantity total included credit quantity
     * @param totalNetQuantity total additional credit quantity
     * @param totalNetAmount total cost of additional credits
     * @param totalPoolCapacity included credit capacity, or {@code null} if unavailable
     * @param additionalBudgetCredits configured additional-credit budget in AI credits,
     *                                or {@code null} if unset
     * @param preventFurtherUsage whether usage stops when the additional budget is exhausted
     * @param fetchedAt time at which the source data was fetched
     * @throws NullPointerException if any reference argument except
     *         {@code totalPoolCapacity} and {@code additionalBudgetCredits} is {@code null}
     */
    public OrgCreditPoolOverview(String org,
                                 YearMonth yearMonth,
                                 BigDecimal totalGrossQuantity,
                                 BigDecimal totalDiscountQuantity,
                                 BigDecimal totalNetQuantity,
                                 BigDecimal totalNetAmount,
                                 BigDecimal totalPoolCapacity,
                                 BigDecimal additionalBudgetCredits,
                                 boolean preventFurtherUsage,
                                 Instant fetchedAt) {
        this(org, yearMonth, totalGrossQuantity, totalDiscountQuantity, totalNetQuantity,
                totalNetAmount, totalPoolCapacity, additionalBudgetCredits,
                preventFurtherUsage, fetchedAt, UsageDataSource.API);
    }

    /**
     * Creates an overview with explicit data-source provenance and derives its
     * included-pool and additional-budget metrics.
     *
     * @param org organization name
     * @param yearMonth month covered by the overview
     * @param totalGrossQuantity total gross credit quantity
     * @param totalDiscountQuantity total included credit quantity
     * @param totalNetQuantity total additional credit quantity
     * @param totalNetAmount total cost of additional credits
     * @param totalPoolCapacity included credit capacity, or {@code null} if unavailable
     * @param additionalBudgetCredits configured additional-credit budget in AI credits,
     *                                or {@code null} if unset
     * @param preventFurtherUsage whether usage stops when the additional budget is exhausted
     * @param fetchedAt time at which the source data was fetched
     * @param dataSource provenance of the returned data
     * @throws NullPointerException if any reference argument except
     *         {@code totalPoolCapacity} and {@code additionalBudgetCredits} is {@code null}
     */
    public OrgCreditPoolOverview(String org,
                                 YearMonth yearMonth,
                                 BigDecimal totalGrossQuantity,
                                 BigDecimal totalDiscountQuantity,
                                 BigDecimal totalNetQuantity,
                                 BigDecimal totalNetAmount,
                                 BigDecimal totalPoolCapacity,
                                 BigDecimal additionalBudgetCredits,
                                 boolean preventFurtherUsage,
                                 Instant fetchedAt,
                                 UsageDataSource dataSource) {
        this.org = Objects.requireNonNull(org, "org must not be null");
        this.yearMonth = Objects.requireNonNull(yearMonth, "yearMonth must not be null");
        this.totalGrossQuantity = Objects.requireNonNull(totalGrossQuantity, "totalGrossQuantity must not be null");
        this.totalDiscountQuantity = Objects.requireNonNull(totalDiscountQuantity, "totalDiscountQuantity must not be null");
        this.totalNetQuantity = Objects.requireNonNull(totalNetQuantity, "totalNetQuantity must not be null");
        this.totalNetAmount = Objects.requireNonNull(totalNetAmount, "totalNetAmount must not be null");
        this.totalPoolCapacity = totalPoolCapacity;
        this.additionalBudgetCredits = additionalBudgetCredits;
        this.preventFurtherUsage = preventFurtherUsage;
        this.fetchedAt = Objects.requireNonNull(fetchedAt, "fetchedAt must not be null");
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");

        if (totalPoolCapacity == null) {
            this.remainingPool = null;
            this.usageRatePercent = null;
        } else {
            this.remainingPool = totalPoolCapacity.subtract(totalDiscountQuantity);
            this.usageRatePercent = totalPoolCapacity.compareTo(BigDecimal.ZERO) == 0
                    ? BigDecimal.ZERO
                    : totalDiscountQuantity
                            .multiply(new BigDecimal("100"))
                            .divide(totalPoolCapacity, 4, RoundingMode.HALF_UP);
        }
        this.additionalCreditsUsedWithinBudget = additionalBudgetCredits == null
                ? BigDecimal.ZERO
                : totalNetQuantity.min(additionalBudgetCredits);
        this.additionalBudgetUsageRatePercent = additionalBudgetCredits == null
                || additionalBudgetCredits.compareTo(BigDecimal.ZERO) == 0
                ? BigDecimal.ZERO
                : additionalCreditsUsedWithinBudget
                        .multiply(new BigDecimal("100"))
                        .divide(additionalBudgetCredits, 4, RoundingMode.HALF_UP);
        this.remainingAdditionalCredits = additionalBudgetCredits == null
                ? BigDecimal.ZERO
                : additionalBudgetCredits.subtract(additionalCreditsUsedWithinBudget);
        this.creditBudgetOverage = additionalBudgetCredits == null
                ? BigDecimal.ZERO
                : totalNetQuantity.subtract(additionalBudgetCredits).max(BigDecimal.ZERO);
    }

    /** Creates an overview with no additional-credit budget configured. */
    public OrgCreditPoolOverview(String org,
                                 YearMonth yearMonth,
                                 BigDecimal totalGrossQuantity,
                                 BigDecimal totalDiscountQuantity,
                                 BigDecimal totalNetQuantity,
                                 BigDecimal totalNetAmount,
                                 BigDecimal totalPoolCapacity,
                                 Instant fetchedAt) {
        this(org, yearMonth, totalGrossQuantity, totalDiscountQuantity, totalNetQuantity,
                totalNetAmount, totalPoolCapacity, null, false, fetchedAt);
    }

    public String getOrg() { return org; }
    public YearMonth getYearMonth() { return yearMonth; }
    public BigDecimal getTotalGrossQuantity() { return totalGrossQuantity; }
    public BigDecimal getTotalDiscountQuantity() { return totalDiscountQuantity; }
    public BigDecimal getTotalNetQuantity() { return totalNetQuantity; }
    public BigDecimal getTotalNetAmount() { return totalNetAmount; }

    /** Returns the included credit capacity, or {@code null} if unavailable. */
    public BigDecimal getTotalPoolCapacity() { return totalPoolCapacity; }

    /** Returns whether the included credit capacity was calculated. */
    public boolean isPoolCapacityAvailable() { return totalPoolCapacity != null; }

    /** Returns the configured additional-credit budget in AI credits, or {@code null} if none is set. */
    public BigDecimal getAdditionalBudgetCredits() { return additionalBudgetCredits; }

    /** Returns whether additional usage is blocked after the configured budget is exhausted. */
    public boolean isPreventFurtherUsage() { return preventFurtherUsage; }

    /** Returns the remaining included credits, or {@code null} if capacity is unavailable. */
    public BigDecimal getRemainingPool() { return remainingPool; }

    /** Returns the included-pool usage rate, or {@code null} if capacity is unavailable. */
    public BigDecimal getUsageRatePercent() { return usageRatePercent; }

    /**
     * Returns the lesser of the total net credit quantity and configured additional
     * credit budget, or zero if no budget is set.
     */
    public BigDecimal getAdditionalCreditsUsedWithinBudget() { return additionalCreditsUsedWithinBudget; }

    /**
     * Returns the used additional budget as a percentage rounded to four decimal places,
     * or zero if the budget is unset or zero.
     */
    public BigDecimal getAdditionalBudgetUsageRatePercent() { return additionalBudgetUsageRatePercent; }

    /** Returns the remaining additional credits, or zero if no budget is set. */
    public BigDecimal getRemainingAdditionalCredits() { return remainingAdditionalCredits; }

    /** Returns the positive additional-credit quantity above the budget, or zero if no budget is set. */
    public BigDecimal getCreditBudgetOverage() { return creditBudgetOverage; }

    /** Returns whether an additional-credit budget is configured. */
    public boolean isAdditionalBudgetSet() { return additionalBudgetCredits != null; }

    /**
     * Returns whether the credit budget overage section should be displayed.
     *
     * <p>Overage is hidden when no additional budget is set or further usage is prevented.</p>
     */
    public boolean isCreditBudgetOverageVisible() {
        return isAdditionalBudgetSet()
                && !preventFurtherUsage;
    }
    public Instant getFetchedAt() { return fetchedAt; }
    public UsageDataSource getDataSource() { return dataSource; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof OrgCreditPoolOverview that)) return false;
        return Objects.equals(org, that.org)
                && Objects.equals(yearMonth, that.yearMonth)
                && Objects.equals(totalGrossQuantity, that.totalGrossQuantity)
                && Objects.equals(totalDiscountQuantity, that.totalDiscountQuantity)
                && Objects.equals(totalNetQuantity, that.totalNetQuantity)
                && Objects.equals(totalNetAmount, that.totalNetAmount)
                && Objects.equals(totalPoolCapacity, that.totalPoolCapacity)
                && Objects.equals(additionalBudgetCredits, that.additionalBudgetCredits)
                && preventFurtherUsage == that.preventFurtherUsage
                && dataSource == that.dataSource;
    }

    @Override
    public int hashCode() {
        return Objects.hash(org, yearMonth, totalGrossQuantity, totalDiscountQuantity,
                totalNetQuantity, totalNetAmount, totalPoolCapacity,
                additionalBudgetCredits, preventFurtherUsage, dataSource);
    }

    @Override
    public String toString() {
        return ("OrgCreditPoolOverview{org='%s', yearMonth=%s, totalDiscountQuantity=%s, "
                + "totalNetQuantity=%s, totalPoolCapacity=%s, additionalBudgetCredits=%s, "
                + "remainingPool=%s, usageRatePercent=%s%%, dataSource=%s}")
                .formatted(org, yearMonth, totalDiscountQuantity,
                        totalNetQuantity, totalPoolCapacity, additionalBudgetCredits,
                        remainingPool, usageRatePercent, dataSource);
    }
}
