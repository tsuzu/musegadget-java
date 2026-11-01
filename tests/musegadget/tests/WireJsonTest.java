package musegadget.tests;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import musegadget.wirejson.JNum;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/** Port of the Go wirejson tests: Python json.dumps byte semantics. */
public final class WireJsonTest {
    private WireJsonTest() {
    }

    private static String str(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public static void runAll() {
        marshalPythonSemantics();
        decodeKeepsNumberShapes();
        truthy();
        encodedShapeStability();
    }

    private static void marshalPythonSemantics() {
        Obj ordered = new Obj().set("b", 1L).set("a", 2L);
        Check.eq("{\"b\":1,\"a\":2}", str(WireJson.marshal(ordered)), "ordered keys kept");
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("b", 1L);
        map.put("a", 2L);
        Check.eq("{\"a\":2,\"b\":1}", str(WireJson.marshal(map)), "maps sorted");
        Check.eq("\"caf\\u00e9\"", str(WireJson.marshal("café")), "ensure_ascii");
        Check.eq("\"a\\\"b\\\\c\\nd\"", str(WireJson.marshal("a\"b\\c\nd")), "escapes");
        Check.eq("\"\\u0001\"", str(WireJson.marshal("")), "control escape");
        Check.eq("\"\\ud83d\\ude00\"", str(WireJson.marshal("😀")), "surrogate pair");
        Check.eq("true", str(WireJson.marshal(Boolean.TRUE)), "true");
        Check.eq("null", str(WireJson.marshal(null)), "null");
        Check.eq("-3", str(WireJson.marshal(-3L)), "int");
        Check.eq("1.5", str(WireJson.marshal(1.5d)), "float");
        Check.eq("2.0", str(WireJson.marshal(2.0d)), "float keeps .0");
        Check.eq("[1,\"x\"]", str(WireJson.marshal(List.of(1L, "x"))), "array");
        Check.eq("1e+20", str(WireJson.marshal(1e20d)), "float scientific");
        Check.eq("1.5e-05", str(WireJson.marshal(1.5e-5d)), "float small scientific");
        Check.eq("0.0001", str(WireJson.marshal(0.0001d)), "float fixed lower bound");
        Check.eq("-0.0", str(WireJson.marshal(-0.0d)), "negative zero");
    }

    private static void decodeKeepsNumberShapes() {
        Object value = WireJson.decode("{\"i\": 7, \"f\": 7.5, \"s\": \"x\", \"n\": null}");
        Map<String, Object> obj = WireJson.asMap(value);
        Check.notNull(obj, "decoded object");
        Check.notNull(WireJson.asInt64(obj.get("i")), "integer preserved");
        Check.notNull(WireJson.asFloat64(obj.get("f")), "float readable");
        Check.isNull(WireJson.asInt64(obj.get("f")), "float not an int");
        Check.eq(new JNum("7"), obj.get("i"), "number raw kept");
        boolean threw = false;
        try {
            WireJson.decode("{\"a\":1} garbage");
        } catch (RuntimeException e) {
            threw = true;
        }
        Check.isTrue(threw, "trailing data rejected");
    }

    private static void truthy() {
        Object[] falsy = {null, Boolean.FALSE, "", new JNum("0"), 0L, List.of(), Map.of()};
        for (Object v : falsy) {
            Check.isFalse(WireJson.truthy(v), "truthy false for " + v);
        }
        Object[] truthyVals = {Boolean.TRUE, "x", new JNum("0.5"), 1L, List.of(1L), Map.of("a", 1L)};
        for (Object v : truthyVals) {
            Check.isTrue(WireJson.truthy(v), "truthy true for " + v);
        }
    }

    private static void encodedShapeStability() {
        Object value = WireJson.decode("{\"z\":1,\"a\":{\"y\":[true,null]}}");
        String out = str(WireJson.marshal(value));
        Check.isTrue(out.startsWith("{\"a\":"), "decoded maps marshal sorted: " + out);
    }
}
