package musegadget.tests;

import java.util.Arrays;
import java.util.Objects;

/** Tiny assertion helpers for the hand-rolled test runner (no JUnit). */
public final class Check {
    private Check() {
    }

    public static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected <" + expected + "> but got <" + actual + ">");
        }
    }

    public static void eqBytes(byte[] expected, byte[] actual, String what) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError(what + ": expected bytes " + Arrays.toString(expected)
                    + " but got " + Arrays.toString(actual));
        }
    }

    public static void isTrue(boolean cond, String what) {
        if (!cond) {
            throw new AssertionError(what + ": expected true");
        }
    }

    public static void isFalse(boolean cond, String what) {
        if (cond) {
            throw new AssertionError(what + ": expected false");
        }
    }

    public static void isNull(Object v, String what) {
        if (v != null) {
            throw new AssertionError(what + ": expected null but got <" + v + ">");
        }
    }

    public static void notNull(Object v, String what) {
        if (v == null) {
            throw new AssertionError(what + ": expected non-null");
        }
    }
}
