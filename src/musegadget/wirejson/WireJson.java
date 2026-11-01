package musegadget.wirejson;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import musegadget.MuseGadgetException;

/**
 * JSON encoding with the byte semantics of Python's
 * {@code json.dumps(v, separators=(",", ":"), ensure_ascii=True)}, which is
 * what the reference SDK puts on the wire for control messages, chat
 * request bodies and pairing record plaintexts. Mirrors the Go port's
 * wirejson package.
 *
 * <p>Value model: {@code null}, {@link Boolean}, {@link String},
 * {@link JNum}, {@link Long}/{@link Integer} (encoded as integers),
 * {@link Double}/{@link Float} (Python float repr), {@link Obj}
 * (insertion-ordered object), {@link Map} (keys sorted on encode),
 * {@link List} (array), {@link RawJson} (verbatim bytes).
 * Decoding produces {@link LinkedHashMap} for objects and
 * {@link ArrayList} for arrays, with numbers as {@link JNum}.
 */
public final class WireJson {
    private WireJson() {
    }

    /** Verbatim JSON bytes, written to the output unchanged (json.RawMessage in Go). */
    public record RawJson(byte[] bytes) {
    }

    public static byte[] marshal(Object v) {
        StringBuilder sb = new StringBuilder();
        encode(sb, v);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static int encodedLen(Object v) {
        try {
            return marshal(v).length;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static void encode(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (v instanceof String s) {
            encodeString(sb, s);
        } else if (v instanceof JNum n) {
            if (!isValidNumber(n.raw())) {
                throw new MuseGadgetException("wirejson: invalid number \"" + n.raw() + "\"");
            }
            sb.append(n.raw());
        } else if (v instanceof RawJson r) {
            sb.append(new String(r.bytes(), StandardCharsets.UTF_8));
        } else if (v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) {
            sb.append(((Number) v).longValue());
        } else if (v instanceof Double d) {
            sb.append(floatLiteral(d));
        } else if (v instanceof Float f) {
            sb.append(floatLiteral(f.doubleValue()));
        } else if (v instanceof Obj o) {
            sb.append('{');
            boolean first = true;
            for (Obj.Pair p : o) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                encodeString(sb, p.key);
                sb.append(':');
                encode(sb, p.value);
            }
            sb.append('}');
        } else if (v instanceof Map<?, ?> m) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                sorted.put((String) e.getKey(), e.getValue());
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                encodeString(sb, e.getKey());
                sb.append(':');
                encode(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof List<?> list) {
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                encode(sb, item);
            }
            sb.append(']');
        } else if (v instanceof Object[] arr) {
            sb.append('[');
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                encode(sb, arr[i]);
            }
            sb.append(']');
        } else {
            throw new MuseGadgetException("wirejson: unsupported type " + v.getClass().getName());
        }
    }

    private static boolean isValidNumber(String s) {
        if (s.isEmpty()) {
            return false;
        }
        try {
            Double.parseDouble(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * Escapes exactly like Python's json encoder with ensure_ascii=True:
     * short escapes for the usual controls, \\uXXXX for anything outside
     * 0x20..0x7E, surrogate pairs above the BMP.
     */
    static void encodeString(StringBuilder sb, String s) {
        sb.append('"');
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int width = Character.charCount(cp);
            if (cp >= 0x20 && cp <= 0x7E && cp != '"' && cp != '\\') {
                sb.append((char) cp);
            } else {
                switch (cp) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    default -> {
                        if (cp <= 0xFFFF) {
                            sb.append(String.format("\\u%04x", cp));
                        } else {
                            int r = cp - 0x10000;
                            sb.append(String.format("\\u%04x\\u%04x", 0xD800 + (r >> 10), 0xDC00 + (r & 0x3FF)));
                        }
                    }
                }
            }
            i += width;
        }
        sb.append('"');
    }

    /**
     * Formats like Python's repr for floats: shortest round-trip, fixed
     * notation for exponents in [-4, 16), ".0" for integral fixed values,
     * scientific otherwise. NaN and infinities use Python's json spellings.
     */
    static String floatLiteral(double f) {
        if (Double.isNaN(f)) {
            return "NaN";
        }
        if (f == Double.POSITIVE_INFINITY) {
            return "Infinity";
        }
        if (f == Double.NEGATIVE_INFINITY) {
            return "-Infinity";
        }
        if (f == 0) {
            return Double.doubleToRawLongBits(f) < 0 ? "-0.0" : "0.0";
        }
        // Shortest round-trip digits via Double.toString + BigDecimal,
        // equivalent to the digit sequence Go's strconv uses.
        BigDecimal bd = new BigDecimal(Double.toString(f)).stripTrailingZeros();
        String digits = bd.unscaledValue().abs().toString();
        int exp = digits.length() - bd.scale() - 1; // exponent of the first digit
        String sign = f < 0 ? "-" : "";
        if (exp >= -4 && exp < 16) {
            int point = exp + 1; // digits before the decimal point
            StringBuilder out = new StringBuilder(sign);
            if (point >= digits.length()) {
                out.append(digits);
                out.append("0".repeat(point - digits.length()));
                out.append(".0");
            } else if (point <= 0) {
                out.append("0.");
                out.append("0".repeat(-point));
                out.append(digits);
            } else {
                out.append(digits, 0, point).append('.').append(digits.substring(point));
            }
            return out.toString();
        }
        StringBuilder out = new StringBuilder(sign);
        out.append(digits.charAt(0));
        if (digits.length() > 1) {
            out.append('.').append(digits.substring(1));
        }
        out.append('e').append(exp < 0 ? '-' : '+');
        String e = Integer.toString(Math.abs(exp));
        if (e.length() < 2) {
            out.append('0');
        }
        out.append(e);
        return out.toString();
    }

    // ------------------------------------------------------------ decoding

    /**
     * Parses JSON, keeping numbers as {@link JNum} so integer values stay
     * distinguishable from floats, as in Python. Trailing data is rejected.
     */
    public static Object decode(byte[] data) {
        return decode(new String(data, StandardCharsets.UTF_8));
    }

    public static Object decode(String text) {
        Parser p = new Parser(text);
        Object v = p.parseValue();
        p.skipWs();
        if (!p.atEnd()) {
            throw new MuseGadgetException("wirejson: trailing data after JSON value");
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> decodeMap(byte[] data) {
        Object v = decode(data);
        if (!(v instanceof Map)) {
            throw new MuseGadgetException("wirejson: expected a JSON object");
        }
        return (Map<String, Object>) v;
    }

    private static final class Parser {
        private final String s;
        private int pos;

        Parser(String s) {
            this.s = s;
        }

        boolean atEnd() {
            return pos >= s.length();
        }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue() {
            skipWs();
            if (pos >= s.length()) {
                throw new MuseGadgetException("wirejson: unexpected end of input");
            }
            char c = s.charAt(pos);
            switch (c) {
                case '{':
                    return parseObject();
                case '[':
                    return parseArray();
                case '"':
                    return parseString();
                case 't':
                    expect("true");
                    return Boolean.TRUE;
                case 'f':
                    expect("false");
                    return Boolean.FALSE;
                case 'n':
                    expect("null");
                    return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        return parseNumber();
                    }
                    throw new MuseGadgetException("wirejson: unexpected character '" + c + "'");
            }
        }

        private void expect(String literal) {
            if (!s.startsWith(literal, pos)) {
                throw new MuseGadgetException("wirejson: invalid literal");
            }
            pos += literal.length();
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != '"') {
                    throw new MuseGadgetException("wirejson: expected object key");
                }
                String key = parseString();
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    throw new MuseGadgetException("wirejson: expected ':' in object");
                }
                pos++;
                map.put(key, parseValue());
                skipWs();
                if (pos >= s.length()) {
                    throw new MuseGadgetException("wirejson: unterminated object");
                }
                char c = s.charAt(pos);
                if (c == ',') {
                    pos++;
                } else if (c == '}') {
                    pos++;
                    return map;
                } else {
                    throw new MuseGadgetException("wirejson: expected ',' or '}' in object");
                }
            }
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (pos >= s.length()) {
                    throw new MuseGadgetException("wirejson: unterminated array");
                }
                char c = s.charAt(pos);
                if (c == ',') {
                    pos++;
                } else if (c == ']') {
                    pos++;
                    return list;
                } else {
                    throw new MuseGadgetException("wirejson: expected ',' or ']' in array");
                }
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder out = new StringBuilder();
            while (true) {
                if (pos >= s.length()) {
                    throw new MuseGadgetException("wirejson: unterminated string");
                }
                char c = s.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new MuseGadgetException("wirejson: unterminated escape");
                    }
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"' -> out.append('"');
                        case '\\' -> out.append('\\');
                        case '/' -> out.append('/');
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> {
                            if (pos + 4 > s.length()) {
                                throw new MuseGadgetException("wirejson: bad \\u escape");
                            }
                            int cp;
                            try {
                                cp = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            } catch (NumberFormatException ex) {
                                throw new MuseGadgetException("wirejson: bad \\u escape", ex);
                            }
                            pos += 4;
                            out.append((char) cp);
                        }
                        default -> throw new MuseGadgetException("wirejson: invalid escape '\\" + e + "'");
                    }
                } else {
                    if (c < 0x20) {
                        throw new MuseGadgetException("wirejson: control character in string");
                    }
                    out.append(c);
                }
            }
        }

        private JNum parseNumber() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') {
                pos++;
            }
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                pos++;
            }
            if (pos < s.length() && s.charAt(pos) == '.') {
                pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
            String raw = s.substring(start, pos);
            if (!isValidNumber(raw) || raw.equals("-")) {
                throw new MuseGadgetException("wirejson: invalid number \"" + raw + "\"");
            }
            return new JNum(raw);
        }
    }

    // ------------------------------------------------------------ helpers

    public static String asString(Object v) {
        return v instanceof String s ? s : null;
    }

    public static Boolean asBool(Object v) {
        return v instanceof Boolean b ? b : null;
    }

    /**
     * Converts a JSON number (or Java integer) to long; float syntax and
     * non-integral values are rejected, mirroring Python's isinstance(int)
     * checks after json parsing. Returns null when not convertible.
     */
    public static Long asInt64(Object v) {
        if (v instanceof JNum n) {
            if (!n.isIntegral()) {
                return null;
            }
            try {
                return n.longValue();
            } catch (RuntimeException e) {
                return null;
            }
        }
        if (v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long) {
            return ((Number) v).longValue();
        }
        return null;
    }

    public static Double asFloat64(Object v) {
        if (v instanceof JNum n) {
            try {
                return n.doubleValue();
            } catch (RuntimeException e) {
                return null;
            }
        }
        if (v instanceof Number num) {
            return num.doubleValue();
        }
        return null;
    }

    /** Python truthiness for JSON values. */
    public static boolean truthy(Object v) {
        if (v == null) {
            return false;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return !s.isEmpty();
        }
        if (v instanceof JNum n) {
            try {
                return n.doubleValue() != 0;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (v instanceof Number num) {
            return num.doubleValue() != 0;
        }
        if (v instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (v instanceof List<?> l) {
            return !l.isEmpty();
        }
        if (v instanceof Obj o) {
            return o.size() > 0;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asSlice(Object v) {
        return v instanceof List ? (List<Object>) v : null;
    }
}
