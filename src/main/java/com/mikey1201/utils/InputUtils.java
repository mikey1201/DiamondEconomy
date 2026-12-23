package com.mikey1201.utils;

public final class InputUtils {

    /**
     * Strictly ASCII digits with an optional decimal part.
     * Rejects signs, whitespace, scientific notation ("1e5"), hex ("0x1p3"),
     * commas, Unicode digits, and non-finite literals ("NaN"/"Infinity").
     */
    private static final String AMOUNT_PATTERN = "[0-9]+(\\.[0-9]+)?";

    /** Plain ASCII digits only. */
    private static final String WHOLE_NUMBER_PATTERN = "[0-9]+";

    private InputUtils() {
    }

    /**
     * Parses a strictly positive amount directly into exact integer cents.
     * Rejects sub-cent precision strings (>2 fractional digits) to prevent
     * silent rounding arbitrage.
     */
    public static long parsePositiveCents(String input) throws IllegalArgumentException {
        validateAmountSyntax(input);
        rejectMoreThanTwoDecimals(input);
        long cents = MoneyMath.parseToCents(input);
        if (cents <= 0L) {
            throw new IllegalArgumentException("Amount must be positive.");
        }
        return cents;
    }

    /**
     * Parses a non-negative amount directly into exact integer cents (allows 0).
     */
    public static long parseNonNegativeCents(String input) throws IllegalArgumentException {
        validateAmountSyntax(input);
        rejectMoreThanTwoDecimals(input);
        long cents = MoneyMath.parseToCents(input);
        if (cents < 0L) {
            throw new IllegalArgumentException("Amount must not be negative.");
        }
        return cents;
    }

    /**
     * Returns true when the input is a valid non-negative decimal string containing
     * a non-zero fractional part (e.g. "0.5", "2.25"), used to surface the
     * user-friendly "cannot deposit/withdraw fractional items" message.
     */
    public static boolean isFractionalDecimal(String input) {
        if (input == null || !input.matches(AMOUNT_PATTERN)) {
            return false;
        }
        int dot = input.indexOf('.');
        if (dot == -1) {
            return false;
        }
        for (int i = dot + 1; i < input.length(); i++) {
            if (input.charAt(i) != '0') {
                return true;
            }
        }
        return false;
    }

    private static void validateAmountSyntax(String input) {
        if (input == null) {
            throw new IllegalArgumentException("Input cannot be null.");
        }
        if (!input.matches(AMOUNT_PATTERN)) {
            throw new IllegalArgumentException("Invalid number: " + input);
        }
    }

    private static void rejectMoreThanTwoDecimals(String input) {
        int dot = input.indexOf('.');
        if (dot != -1 && input.length() - dot - 1 > 2) {
            throw new IllegalArgumentException("Too many decimal places: " + input);
        }
    }

    /**
     * Parses a positive whole number into an int. Accepts plain integers ("5")
     * as well as zero-fraction whole decimals ("5.0", "5.00" — preserving v1.2.2
     * behavior), while rejecting fractional decimals ("5.5"), non-ASCII digits,
     * signs, scientific notation, and values exceeding Integer.MAX_VALUE.
     */
    public static int parsePositiveWholeInt(String input) throws IllegalArgumentException {
        if (input == null) {
            throw new IllegalArgumentException("Input cannot be null.");
        }
        String wholePart = input;
        if (!input.matches(WHOLE_NUMBER_PATTERN)) {
            if (input.matches(AMOUNT_PATTERN) && !isFractionalDecimal(input)) {
                wholePart = input.substring(0, input.indexOf('.'));
            } else {
                throw new IllegalArgumentException("Invalid whole number: " + input);
            }
        }
        final long value;
        try {
            value = Long.parseLong(wholePart);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Number is too large: " + input);
        }
        if (value == 0) {
            throw new IllegalArgumentException("Amount must be positive.");
        }
        if (value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Number is too large: " + input);
        }
        return (int) value;
    }

    /**
     * Parses a strict positive page number (1..Integer.MAX_VALUE, plain ASCII digits).
     */
    public static int parsePageNumber(String input) throws IllegalArgumentException {
        if (input == null || !input.matches(WHOLE_NUMBER_PATTERN)) {
            throw new IllegalArgumentException("Invalid page number: " + input);
        }
        return parsePositiveWholeInt(input);
    }
}
