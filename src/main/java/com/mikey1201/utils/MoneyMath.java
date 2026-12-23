package com.mikey1201.utils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

/**
 * Exact integer-cent monetary arithmetic.
 *
 * All balances and transactions are stored and compared in integer cents
 * (1 currency unit = 100 cents), eliminating IEEE-754 floating-point drift
 * (e.g. 0.1 + 0.2 == 0.30000000000000004) and unrounded comparison bugs.
 */
public final class MoneyMath {

    /**
     * Maximum supported balance in cents (90 quadrillion currency units).
     * Leaves headroom below Long.MAX_VALUE so overflow checks never wrap silently.
     */
    public static final long MAX_BALANCE_CENTS = 9_000_000_000_000_000_000L;

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1_000);
    private static final BigDecimal MAX_CENTS_BD = BigDecimal.valueOf(MAX_BALANCE_CENTS);
    private static final BigDecimal MIN_CENTS_BD = BigDecimal.valueOf(-MAX_BALANCE_CENTS);
    private static final int MAX_PARSE_LENGTH = 64;

    private static final String[] SHORT_SUFFIXES = {"K", "M", "B", "T", "Q"};
    private static final BigDecimal[] SHORT_DIVISORS = {
            new BigDecimal("1000"),
            new BigDecimal("1000000"),
            new BigDecimal("1000000000"),
            new BigDecimal("1000000000000"),
            new BigDecimal("1000000000000000")
    };

    private MoneyMath() {
    }

    /**
     * Converts a finite double dollar amount to integer cents using HALF_UP rounding.
     * Normalizes -0.0 to 0. Throws IllegalArgumentException if non-finite or overflowing.
     */
    public static long toCents(double amount) {
        if (!Double.isFinite(amount)) {
            throw new IllegalArgumentException("Amount must be finite: " + amount);
        }
        if (amount == 0.0) {
            return 0L;
        }
        BigDecimal cents = BigDecimal.valueOf(amount)
                .multiply(HUNDRED)
                .setScale(0, RoundingMode.HALF_UP);
        if (cents.compareTo(MAX_CENTS_BD) > 0 || cents.compareTo(MIN_CENTS_BD) < 0) {
            throw new IllegalArgumentException("Amount exceeds supported balance range: " + amount);
        }
        return cents.longValueExact();
    }

    /**
     * Converts a numeric string to exact integer cents while guarding against
     * extreme scientific-notation CPU/memory blowups before scaling.
     */
    public static long parseToCents(String input) {
        if (input == null || input.isBlank() || input.length() > MAX_PARSE_LENGTH) {
            throw new IllegalArgumentException("Invalid number: " + input);
        }
        BigDecimal bd;
        try {
            bd = new BigDecimal(input);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid number: " + input, e);
        }
        if (bd.signum() == 0) {
            return 0L;
        }
        // Use 64-bit long so extreme exponents like "1e2147483647" cannot wrap signed int
        long magnitude = (long) bd.precision() - (long) bd.scale();
        if (magnitude > 18L) {
            throw new IllegalArgumentException("Number exceeds supported balance range: " + input);
        }
        if (magnitude < -4L) {
            return 0L;
        }
        BigDecimal cents = bd.multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP);
        if (cents.compareTo(MAX_CENTS_BD) > 0 || cents.compareTo(MIN_CENTS_BD) < 0) {
            throw new IllegalArgumentException("Number exceeds supported balance range: " + input);
        }
        return cents.longValueExact();
    }

    /**
     * Converts integer whole units (e.g. item count) to cents with overflow checking.
     */
    public static long wholeUnitsToCents(long units) {
        if (units < 0) {
            throw new IllegalArgumentException("Units must not be negative: " + units);
        }
        if (units > MAX_BALANCE_CENTS / 100L) {
            throw new ArithmeticException("Whole units exceed max balance: " + units);
        }
        return units * 100L;
    }

    /**
     * Converts integer cents back to a double dollar value for Vault API interop.
     */
    public static double toDollars(long cents) {
        return cents / 100.0;
    }

    /**
     * Checked addition capped at MAX_BALANCE_CENTS.
     */
    public static long safeAdd(long a, long b) {
        long sum = Math.addExact(a, b);
        if (sum > MAX_BALANCE_CENTS || sum < -MAX_BALANCE_CENTS) {
            throw new ArithmeticException("Balance overflow");
        }
        return sum;
    }

    /**
     * Formats cents with 2 decimal places using Locale.ROOT (always '.', never ',').
     */
    public static String format(long cents) {
        boolean negative = cents < 0;
        long abs = negative ? (cents == Long.MIN_VALUE ? MAX_BALANCE_CENTS : -cents) : cents;
        long whole = abs / 100L;
        long frac = abs % 100L;
        return String.format(Locale.ROOT, "%s%d.%02d", negative ? "-" : "", whole, frac);
    }

    /**
     * Formats cents with thousands separators and 2 decimal places using exact
     * integer math (never loses cent precision above 2^53).
     */
    public static String formatCommas(long cents) {
        boolean negative = cents < 0;
        long abs = negative ? (cents == Long.MIN_VALUE ? MAX_BALANCE_CENTS : -cents) : cents;
        long whole = abs / 100L;
        long frac = abs % 100L;
        DecimalFormat df = new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.ROOT));
        return String.format(Locale.ROOT, "%s%s.%02d", negative ? "-" : "", df.format(whole), frac);
    }

    /**
     * Formats cents in compact human-readable notation (e.g. "1.01K", "3.5M", "1.1B")
     * using exact {@link BigDecimal} {@link RoundingMode#HALF_UP} scaling and clean
     * boundary promotion (e.g. 999,999.99 -> "1M", never "1000K").
     */
    public static String formatShort(long cents) {
        boolean negative = cents < 0;
        long absCents = negative ? (cents == Long.MIN_VALUE ? MAX_BALANCE_CENTS : -cents) : cents;
        if (absCents < 100_000L) { // < 1,000.00
            return format(cents);
        }
        BigDecimal absDollars = BigDecimal.valueOf(absCents, 2);
        int idx = 0;
        while (idx + 1 < SHORT_DIVISORS.length && absDollars.compareTo(SHORT_DIVISORS[idx + 1]) >= 0) {
            idx++;
        }
        BigDecimal scaled = absDollars.divide(SHORT_DIVISORS[idx], 2, RoundingMode.HALF_UP);
        if (scaled.compareTo(THOUSAND) >= 0 && idx + 1 < SHORT_SUFFIXES.length) {
            idx++;
            scaled = absDollars.divide(SHORT_DIVISORS[idx], 2, RoundingMode.HALF_UP);
        }
        String sign = negative ? "-" : "";
        return sign + trimTrailingZeros(scaled.toPlainString()) + SHORT_SUFFIXES[idx];
    }

    private static String trimTrailingZeros(String s) {
        if (!s.contains(".")) {
            return s;
        }
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '0') {
            end--;
        }
        if (end > 0 && s.charAt(end - 1) == '.') {
            end--;
        }
        return s.substring(0, end);
    }
}
