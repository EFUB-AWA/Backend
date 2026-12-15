package com.irion.irion_backend.domain.analysis.calculation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

final class LoanRepaymentCalculator {
    static final BigDecimal ANNUAL_PERCENT = new BigDecimal("4.5");
    static final int TERM_MONTHS = 60;
    private static final BigDecimal MONTHLY_RATE = ANNUAL_PERCENT.divide(BigDecimal.valueOf(1200));

    private LoanRepaymentCalculator() {}

    record Payment(long interest, long principal) {
        long total() {
            return Math.addExact(interest, principal);
        }
    }

    static List<Payment> schedule(long loanAmount) {
        if (loanAmount < 0) throw new IllegalArgumentException("Negative loan principal");
        var growth = BigDecimal.ONE.add(MONTHLY_RATE).pow(TERM_MONTHS);
        long installment = BigDecimal.valueOf(loanAmount).multiply(MONTHLY_RATE).multiply(growth)
                .divide(growth.subtract(BigDecimal.ONE), 0, RoundingMode.HALF_UP).longValueExact();
        var payments = new ArrayList<Payment>(TERM_MONTHS);
        long balance = loanAmount;
        for (int month = 1; month <= TERM_MONTHS; month++) {
            long interest = BigDecimal.valueOf(balance).multiply(MONTHLY_RATE)
                    .setScale(0, RoundingMode.HALF_UP).longValueExact();
            long principal = month == TERM_MONTHS ? balance : Math.min(balance, installment - interest);
            payments.add(new Payment(interest, principal));
            balance -= principal;
        }
        return List.copyOf(payments);
    }
}
