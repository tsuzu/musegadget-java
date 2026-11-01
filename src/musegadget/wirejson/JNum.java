package musegadget.wirejson;

import musegadget.MuseGadgetException;

/**
 * A JSON number kept in textual form, so integers and floats stay
 * distinguishable as they are in Python after json parsing. Mirrors the
 * role of encoding/json.Number in the Go port.
 */
public final class JNum {
    private final String raw;

    public JNum(String raw) {
        this.raw = raw;
    }

    public static JNum of(long value) {
        return new JNum(Long.toString(value));
    }

    public static JNum of(double value) {
        return new JNum(WireJson.floatLiteral(value));
    }

    public String raw() {
        return raw;
    }

    /** True when the literal has integer syntax (no '.', 'e'/'E'), like Python's int check. */
    public boolean isIntegral() {
        return raw.indexOf('.') < 0 && raw.indexOf('e') < 0 && raw.indexOf('E') < 0;
    }

    public long longValue() {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new MuseGadgetException("wirejson: number is not an int64: " + raw, e);
        }
    }

    public double doubleValue() {
        return Double.parseDouble(raw);
    }

    @Override
    public String toString() {
        return raw;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof JNum n && raw.equals(n.raw);
    }

    @Override
    public int hashCode() {
        return raw.hashCode();
    }
}
