package com.irion.irion_backend.domain.analysis.calculation;

import com.irion.irion_backend.domain.analysis.calculation.CalculationPolicy.Evaluation;
import com.irion.irion_backend.domain.analysis.calculation.CalculationPolicy.Financials;
import com.irion.irion_backend.domain.analysis.calculation.CalculationPolicy.OpeningCost;
import com.irion.irion_backend.domain.analysis.calculation.CalculationPolicy.Scored;
import com.irion.irion_backend.domain.analysis.dto.CalculatedPropertyResult;
import com.irion.irion_backend.domain.analysis.dto.StressTestResult;
import com.irion.irion_backend.domain.analysis.entity.PropertySnapshotV1;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

@Component
@Profile("analysis-api")
public class PolicyFinancialCalculator implements FinancialCalculator {
    private final Optional<CalculationPolicy> policy;

    public PolicyFinancialCalculator(Optional<CalculationPolicy> policy) {
        this.policy = policy;
    }

    @Override
    public Result calculate(Map<String, Object> condition, List<PropertySnapshotV1> properties) {
        var ids = properties.stream().map(PropertySnapshotV1::candidatePropertyId).toList();
        var uniqueIds = Set.copyOf(ids);
        if (ids.isEmpty() || ids.size() != uniqueIds.size()) {
            throw new IllegalArgumentException("Expected distinct candidate properties");
        }
        var rules = policy.orElseThrow(() -> new IllegalStateException("No approved calculation policy"))
                .evaluate(condition, properties);
        if (!rules.monthlySales().keySet().equals(uniqueIds)) {
            throw new IllegalArgumentException("Expected approved monthly sales for every requested property");
        }

        BigDecimal overhead = amount(condition.get("monthlyLaborCost"), "monthlyLaborCost")
                .add(amount(condition.get("monthlyOtherOperatingCost"), "monthlyOtherOperatingCost"));
        boolean mvp = MvpFinancialPolicy.VERSION.equals(rules.version());
        long loan = mvp ? amount(condition.get("loanAmount"), "loanAmount").longValueExact() : 0;
        var schedule = LoanRepaymentCalculator.schedule(loan);
        BigDecimal installment = BigDecimal.valueOf(schedule.get(0).total());
        BigDecimal capital = amount(condition.get("availableCapital"), "availableCapital").add(BigDecimal.valueOf(loan));
        BigDecimal rate = amount(condition.get("costOfSalesRate"), "costOfSalesRate");
        if (rate.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new IllegalArgumentException("Cost rate exceeds 100 percent");
        }

        var ranked = properties.stream().map(property -> {
            var financials = calculateProperty(property, rules.monthlySales().get(property.candidatePropertyId()),
                    overhead, capital, rate, installment, rules.openingCosts());
            return rules.assessment().apply(financials);
        }).sorted(rules.ranking()).toList();

        var rows = new HashMap<Long, CalculatedPropertyResult>();
        var financialsById = new HashMap<Long, Financials>();
        var assessments = new HashMap<String, Object>();
        var variableCosts = new HashMap<String, String>();
        var approvedSales = new HashMap<String, String>();
        for (int i = 0; i < ranked.size(); i++) {
            Scored current = ranked.get(i);
            if (i > 0 && rules.ranking().compare(ranked.get(i - 1), current) == 0) {
                throw new IllegalArgumentException("Approved ranking rules must resolve ties");
            }
            Financials f = current.financials();
            financialsById.put(f.id(), f);
            if (!current.details().isEmpty()) assessments.put(Long.toString(f.id()), current.details());
            rows.put(f.id(), toResult(current, i + 1, rules.wonRounding()));
            approvedSales.put(Long.toString(f.id()), f.sales().toPlainString());
            variableCosts.put(Long.toString(f.id()), f.variableCost().toPlainString());
        }
        var assumptions = new HashMap<>(rules.assumptions());
        if (!assessments.isEmpty()) assumptions.put("stabilityByProperty", assessments);
        var audit = Map.of(
                "approvedMonthlySalesWonByProperty", approvedSales,
                "monthlyVariableCostWonByProperty", variableCosts,
                "openingCosts", rules.openingCosts().stream().map(Enum::name).sorted().toList(),
                "capitalBasis", mvp ? "availableCapital + loanAmount" : "availableCapital", "wonRounding", rules.wonRounding().name());
        if (assumptions.putIfAbsent("financialCalculation", audit) != null) {
            throw new IllegalArgumentException("financialCalculation is reserved for the arithmetic audit");
        }
        var ordered = ids.stream().map(rows::get).toList();
        if (!mvp) {
            return new Result(ordered, Map.copyOf(assumptions), rules.version(), rules.dataCutoffAt(), rules.horizonMonths());
        }
        assumptions.put("propertyDisplayData", propertyDisplayData(condition, properties, rows, financialsById, rules));
        var scenarios = new HashMap<Long, List<StressTestResult>>();
        for (var property : properties) {
            long id = property.candidatePropertyId();
            scenarios.put(id, StressTestCalculator.calculate(rows.get(id), schedule, sales -> rules.assessment().apply(
                    calculateProperty(property, sales, overhead, capital, rate, installment, rules.openingCosts()))));
        }
        assumptions.put("loanRepayment", Map.of("annualRatePercent", LoanRepaymentCalculator.ANNUAL_PERCENT,
                "termMonths", LoanRepaymentCalculator.TERM_MONTHS, "method", "EQUAL_INSTALLMENT",
                "disbursement", "FULL_AT_OPENING", "firstPaymentMonth", 1,
                "regularPaymentWon", installment, "wonRounding", "HALF_UP", "finalPayment", "REMAINING_PRINCIPAL_PLUS_INTEREST"));
        assumptions.put("stressTest", Map.of("version", StressTestCalculator.VERSION,
                "assessmentPolicy", rules.version(), "horizonMonths", StressTestCalculator.MONTHS,
                "salesDecreasePercent", StressTestCalculator.DECREASES, "duration", "FULL_HORIZON",
                "loanBasis", "loanRepayment", "depletionThresholdWon", 0, "wonRounding", "HALF_UP"));
        return new Result(ordered, Map.copyOf(assumptions), rules.version() + "+" + StressTestCalculator.VERSION,
                rules.dataCutoffAt(), StressTestCalculator.MONTHS, Map.copyOf(scenarios));
    }

    //매물 분기별 예상 수익, 생존 가능 기간, 분기별 상권 통계 추이
    private static Map<String, Object> propertyDisplayData(
            Map<String, Object> condition, List<PropertySnapshotV1> properties,
            Map<Long, CalculatedPropertyResult> rows, Map<Long, Financials> financialsById, Evaluation rules
    ) {
        int forecastYear = rules.dataCutoffAt()
                .atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(ZoneId.of("Asia/Seoul"))
                .getYear() + 1;

        var displayByProperty = new HashMap<String, Object>();
        for (var property : properties) {
            long id = property.candidatePropertyId();
            var row = rows.get(id);
            var financials = financialsById.get(id);
            var areaStatistics = readAreaStatistics(condition, property.commercialAreaCode());
            var trendPoints = readTrendPoints(areaStatistics);
            var profitByQuarter = forecastProfitByQuarter(
                    areaStatistics, trendPoints, financials, rules.wonRounding());
            var quarterlyProfitForecast = IntStream.rangeClosed(1, 4)
                    .mapToObj(quarter -> Map.<String, Object>of(
                            "quarterCode", Integer.toString(forecastYear) + quarter,
                            "quarterLabel", quarter + "분기",
                            "monthlyOperatingProfitWon", profitByQuarter.getOrDefault(
                                    quarter, row.monthlyOperatingProfit())
                    ))
                    .toList();

            var display = new HashMap<String, Object>();
            display.put("quarterlyProfitForecast", quarterlyProfitForecast);
            display.put("commercialTrend", Map.of("points", trendPoints));

            var survivalMonths = MvpFinancialPolicy.survivalMonthsForDisplay(financials);
            if (survivalMonths != null) {
                display.put("survivalMonths", survivalMonths);
            }
            displayByProperty.put(Long.toString(id), Map.copyOf(display));
        }
        return Map.copyOf(displayByProperty);
    }

    private static Map<?, ?> readAreaStatistics(Map<String, Object> condition, String areaCode) {
        if (condition.get("seoulCommercialStatistics") instanceof Map<?, ?> statistics
                && statistics.get("byCommercialAreaCode") instanceof Map<?, ?> byArea
                && byArea.get(areaCode) instanceof Map<?, ?> area) {
            return area;
        }
        return Map.of();
    }

    private static List<?> readTrendPoints(Map<?, ?> areaStatistics) {
        return areaStatistics.get("commercialTrendPoints") instanceof List<?> points ? points : List.of();
    }

    private static Map<Integer, Long> forecastProfitByQuarter(
            Map<?, ?> areaStatistics, List<?> trendPoints, Financials financials, RoundingMode rounding
    ) {
        Object baseline = areaStatistics.get("reportedSalesAmountWon");
        if (baseline == null || trendPoints.isEmpty()) {
            return Map.of();
        }
        var baselineSales = amount(baseline, "reportedSalesAmountWon");
        if (baselineSales.signum() == 0) {
            return Map.of();
        }

        var profitByQuarter = new HashMap<Integer, Long>();
        var variableCostRate = financials.ratePercent().movePointLeft(2);
        for (var point : trendPoints) {
            if (!(point instanceof Map<?, ?> observation)
                    || !(observation.get("quarterCode") instanceof String quarterCode)
                    || !quarterCode.matches("[0-9]{4}[1-4]")
                    || !(observation.get("reportedSalesAmountWon") instanceof Number reportedSales)) {
                continue;
            }
            var observedSales = new BigDecimal(reportedSales.toString());
            if (observedSales.signum() < 0) {
                continue;
            }

            // Keep the latest store count and apply the observed area-sales ratio for this quarter.
            var forecastSales = financials.sales().multiply(observedSales)
                    .divide(baselineSales, 16, RoundingMode.HALF_UP);
            var variableCost = forecastSales.multiply(variableCostRate);
            var profit = forecastSales.subtract(variableCost).subtract(financials.fixedCost());
            profitByQuarter.put(quarterCode.charAt(4) - '0', won(profit, rounding));
        }
        return profitByQuarter;
    }

    private static Financials calculateProperty(PropertySnapshotV1 property, BigDecimal sales, BigDecimal overhead,
                                               BigDecimal capital, BigDecimal rate, BigDecimal installment,
                                               Set<OpeningCost> openingCosts) {
        if (sales.signum() < 0) throw new IllegalArgumentException("Negative monthly sales");
        var occupancy = amount(property.monthlyRent(), "monthlyRent")
                .add(amount(property.monthlyManagementFee(), "monthlyManagementFee"));
        var fixed = overhead.add(occupancy);
        var fraction = rate.movePointLeft(2);
        var variable = sales.multiply(fraction);
        var profit = sales.subtract(variable).subtract(fixed);
        var margin = BigDecimal.ONE.subtract(fraction);
        BigDecimal threshold = null;
        if (fixed.signum() == 0) {
            threshold = BigDecimal.ZERO;
        } else if (margin.signum() > 0) {
            threshold = fixed.divide(margin, 0, RoundingMode.CEILING);
        }
        String status = CalculatedPropertyResult.UNREACHABLE;
        if (threshold != null) {
            status = profit.signum() >= 0 ? "ACHIEVED" : "NOT_ACHIEVED";
        }

        BigDecimal required = BigDecimal.ZERO;
        for (OpeningCost item : openingCosts) {
            required = required.add(switch (item) {
                case DEPOSIT -> amount(property.deposit(), "deposit");
                case KEY_MONEY -> amount(property.keyMoney(), "keyMoney");
            });
        }
        return new Financials(property.candidatePropertyId(), sales, fixed, variable, rate, profit,
                threshold, status, required, capital.subtract(required), occupancy, installment);
    }

    private static CalculatedPropertyResult toResult(Scored scored, int rank, RoundingMode rounding) {
        var f = scored.financials();
        var row = new CalculatedPropertyResult(f.id(), won(f.sales(), rounding), won(f.fixedCost(), rounding),
                f.ratePercent(), won(f.profit(), rounding), f.breakEvenSales() == null ? null : f.breakEvenSales().longValueExact(),
                f.breakEvenStatus(), won(f.requiredCash(), rounding), won(f.operatingCash(), rounding), scored.score(),
                scored.band().grade(), rank, scored.band().reason());
        row.requireComplete();
        return row;
    }

    private static BigDecimal amount(Object value, String name) {
        if (value == null) throw new IllegalArgumentException("Missing " + name);
        var decimal = new BigDecimal(value.toString());
        if (decimal.signum() < 0) throw new IllegalArgumentException("Negative " + name);
        return decimal;
    }

    private static long won(BigDecimal amount, RoundingMode rounding) {
        return amount.setScale(0, rounding).longValueExact();
    }
}
