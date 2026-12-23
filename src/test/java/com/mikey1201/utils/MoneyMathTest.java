package com.mikey1201.utils;

import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class MoneyMathTest {

    @Test
    void ieee754DriftEliminatedInCents() {
        long a = MoneyMath.toCents(0.1);
        long b = MoneyMath.toCents(0.2);
        assertEquals(30L, a + b);
        assertEquals(30L, MoneyMath.toCents(0.1 + 0.2));
        assertEquals("0.30", MoneyMath.format(30L));
    }

    @Test
    void tenThousandSequentialFractionalOperationsStayExact() {
        long bal = 0L;
        for (int i = 0; i < 10_000; i++) {
            bal = MoneyMath.safeAdd(bal, MoneyMath.toCents(0.1));
        }
        assertEquals(100_000L, bal); // 1000.00
        for (int i = 0; i < 10_000; i++) {
            bal -= MoneyMath.toCents(0.1);
        }
        assertEquals(0L, bal);
    }

    @Test
    void halfUpRoundingBoundaries() {
        assertEquals(1L, MoneyMath.toCents(0.005));
        assertEquals(0L, MoneyMath.toCents(0.004));
        assertEquals(200L, MoneyMath.toCents(1.9999999));
        assertEquals(0L, MoneyMath.toCents(-0.0));
    }

    @ParameterizedTest
    @ValueSource(doubles = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.MAX_VALUE, -Double.MAX_VALUE})
    void rejectsNonFiniteAndOverflowDoubles(double bad) {
        assertThrows(IllegalArgumentException.class, () -> MoneyMath.toCents(bad));
    }

    @Test
    void safeAddRejectsOverflowBeyondCeiling() {
        assertThrows(ArithmeticException.class, () -> MoneyMath.safeAdd(MoneyMath.MAX_BALANCE_CENTS, 1L));
        assertThrows(ArithmeticException.class, () -> MoneyMath.safeAdd(Long.MAX_VALUE, 1L));
    }

    @Test
    void formattingIsLocaleIndependentUnderGermanAndTurkishLocales() {
        Locale original = Locale.getDefault();
        try {
            for (Locale loc : new Locale[]{Locale.GERMAN, new Locale("tr", "TR")}) {
                Locale.setDefault(loc);
                assertEquals("1234.50", MoneyMath.format(123450L));
                assertEquals("1,234.50", MoneyMath.formatCommas(123450L));
                assertEquals("1.23K", MoneyMath.formatShort(123450L));
                assertEquals("2.5M", MoneyMath.formatShort(250_000_000L));
                assertEquals("1B", MoneyMath.formatShort(100_000_000_000L));
                assertEquals("1.5T", MoneyMath.formatShort(150_000_000_000_000L));
            }
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void guardsExtremeExponentsExactHighCommasAndShortRoundingBoundaries() {
        // Must reject extreme exponents immediately without OOM/CPU hang (including Integer.MAX_VALUE wrap)
        assertThrows(IllegalArgumentException.class, () -> MoneyMath.parseToCents("1e100000000"));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath.parseToCents("1e2147483647"));
        assertEquals(0L, MoneyMath.parseToCents("1e-100000000"));

        // Exact integer comma formatting above double 2^53 precision limit
        long hugeCents = 90_071_992_547_409_931L; // > 2^53
        assertEquals("900,719,925,474,099.31", MoneyMath.formatCommas(hugeCents));

        // Short format exact HALF_UP rounding & boundary promotion
        assertEquals("1.01K", MoneyMath.formatShort(100_500L));
        assertEquals("1M", MoneyMath.formatShort(99_999_999L));
        assertEquals("1B", MoneyMath.formatShort(99_999_999_999L));
    }
}
