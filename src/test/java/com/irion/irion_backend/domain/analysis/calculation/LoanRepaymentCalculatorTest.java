package com.irion.irion_backend.domain.analysis.calculation;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class LoanRepaymentCalculatorTest {
    @ParameterizedTest
    @CsvSource({"0,0,0,0", "10000000,186430,37500,36942", "100000000,1864302,375000,369415"})
    void repaysTheOriginalPrincipalWithInterestOnTheOutstandingBalance(
            long loan, long installment, long firstInterest, long secondInterest) {
        var schedule = LoanRepaymentCalculator.schedule(loan);
        assertEquals(60, schedule.size());
        assertEquals(firstInterest, schedule.get(0).interest());
        assertEquals(secondInterest, schedule.get(1).interest());
        long balance = loan;
        for (int i = 0; i < schedule.size(); i++) {
            var payment = schedule.get(i);
            // 4.5% / 12 = 3 / 800. Round to the nearest won.
            assertEquals((balance * 3 + 400) / 800, payment.interest());
            if (i < 59) assertEquals(installment, payment.total());
            if (loan > 0) assertTrue(payment.principal() > 0);
            balance -= payment.principal();
            assertTrue(balance >= 0);
        }
        assertEquals(0, balance);
    }
}
