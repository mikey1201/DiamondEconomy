package com.mikey1201.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class InputUtilsTest {

    @Test
    void parsesValidCentsWholeIntsAndPages() {
        assertEquals(64, InputUtils.parsePositiveWholeInt("64"));
        assertEquals(5, InputUtils.parsePositiveWholeInt("5.0"));
        assertEquals(5, InputUtils.parsePositiveWholeInt("5.00"));
        assertEquals(Integer.MAX_VALUE, InputUtils.parsePositiveWholeInt("2147483647"));
        assertEquals(1050L, InputUtils.parsePositiveCents("10.50"));
        assertEquals(1L, InputUtils.parsePositiveCents("0.01"));
        assertEquals(0L, InputUtils.parseNonNegativeCents("0"));
        assertEquals(0L, InputUtils.parseNonNegativeCents("0.00"));
        assertEquals(3, InputUtils.parsePageNumber("3"));
    }

    @Test
    void detectsFractionalDecimals() {
        assertTrue(InputUtils.isFractionalDecimal("0.5"));
        assertTrue(InputUtils.isFractionalDecimal("2.25"));
        assertTrue(InputUtils.isFractionalDecimal("10.01"));
        assertFalse(InputUtils.isFractionalDecimal("5"));
        assertFalse(InputUtils.isFractionalDecimal("5.0"));
        assertFalse(InputUtils.isFractionalDecimal("5.00"));
        assertFalse(InputUtils.isFractionalDecimal("NaN"));
        assertFalse(InputUtils.isFractionalDecimal("-0.5"));
        assertFalse(InputUtils.isFractionalDecimal(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "NaN", "Infinity", "-Infinity", "-5", "-0.0", "0", "0.0", "0.00",
            "1e5", "1E-3", "0x1p3", "0x10",
            " 10", "10 ", "+10", "1,5", "1,000", "1_000",
            "abc", "", "10.123.4", "5.", ".5",
            "\u0661\u0660\u0660", "\uFF11\uFF10\uFF10"
    })
    void parsePositiveCentsRejectsInvalid(String input) {
        assertThrows(IllegalArgumentException.class, () -> InputUtils.parsePositiveCents(input),
                "Should reject cents: '" + input + "'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.001", "0.004", "0.005", "0.009", "10.123", "99999999999999999999999999"})
    void parsePositiveCentsRejectsSubCentAndOverflow(String input) {
        assertThrows(IllegalArgumentException.class, () -> InputUtils.parsePositiveCents(input),
                "Should reject sub-cent or overflow: '" + input + "'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"NaN", "-0.1", "-0.0", "Infinity", "1e5", "-1", "", "0.001"})
    void parseNonNegativeCentsRejectsInvalid(String input) {
        assertThrows(IllegalArgumentException.class, () -> InputUtils.parseNonNegativeCents(input),
                "Should reject: '" + input + "'");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0", "-1", "2147483648", "99999999999999999999",
            "1.5", "NaN", "1e3", "+5", " 7", "7 ", "abc", "",
            "\u0665", "\uFF15"
    })
    void parsePositiveWholeIntRejectsInvalid(String input) {
        assertThrows(IllegalArgumentException.class, () -> InputUtils.parsePositiveWholeInt(input),
                "Should reject: '" + input + "'");
    }

    @Test
    void parsePageNumberRejectsDecimals() {
        assertThrows(IllegalArgumentException.class, () -> InputUtils.parsePageNumber("1.0"));
        assertThrows(IllegalArgumentException.class, () -> InputUtils.parsePageNumber("0"));
    }
}
