package musegadget.executor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import musegadget.MuseGadgetException;
import musegadget.wirejson.JNum;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * One validated drop-in command definition (Go: DropInCommand in
 * commands.go). Validation lives in {@link Commands#parseDropIn}.
 */
public final class DropInCommand {
    public final String name;
    public final String description;
    public final List<String> argv;
    public final List<Param> required;
    public final List<Param> optional;
    public final int timeoutMs;

    public DropInCommand(String name, String description, List<String> argv,
                         List<Param> required, List<Param> optional, int timeoutMs) {
        this.name = name;
        this.description = description;
        this.argv = List.copyOf(argv);
        this.required = required == null ? List.of() : List.copyOf(required);
        this.optional = optional == null ? List.of() : List.copyOf(optional);
        this.timeoutMs = timeoutMs;
    }

    /** Renders the commands_v2 spec entry for this command. */
    public Obj spec() {
        CommandSpec spec = new CommandSpec(description, required, optional,
                timeoutMs + Commands.SPEC_TIMEOUT_GRACE_MS);
        return spec.toObj();
    }

    List<Param> paramSpecs() {
        List<Param> merged = new ArrayList<>(required);
        merged.addAll(optional);
        return merged;
    }

    /**
     * Validates invoke params against the declared spec and returns the
     * checked object, keys in required-then-optional order. Undeclared
     * params are dropped, as in the reference.
     */
    public Obj checkParams(Map<String, Object> params) {
        for (Param param : required) {
            if (!params.containsKey(param.name)) {
                throw new MuseGadgetException(param.name + " is required");
            }
        }
        Obj checked = new Obj();
        for (Param param : paramSpecs()) {
            if (!params.containsKey(param.name)) {
                continue;
            }
            Object value = params.get(param.name);
            if (!paramTypeMatches(param.spec.type, value)) {
                String article = "aeiou".indexOf(param.spec.type.charAt(0)) >= 0 ? "an" : "a";
                throw new MuseGadgetException(param.name + " must be " + article + " " + param.spec.type);
            }
            checked.set(param.name, value);
        }
        return checked;
    }

    static boolean paramTypeMatches(String paramType, Object value) {
        switch (paramType) {
            case "string":
                return value instanceof String;
            case "integer":
                if (value instanceof JNum n) {
                    if (!n.isIntegral()) {
                        return false;
                    }
                    try {
                        n.longValue();
                        return true;
                    } catch (RuntimeException e) {
                        return false;
                    }
                }
                // Decoded JSON numbers are JNum; Java integral types are
                // accepted for programmatically built params. Booleans and
                // floating point values are not integers.
                return value instanceof Byte || value instanceof Short
                        || value instanceof Integer || value instanceof Long;
            case "number":
                return value instanceof JNum || value instanceof Number;
            case "boolean":
                return value instanceof Boolean;
            case "object":
                return value instanceof Map;
            case "array":
                return value instanceof List;
            default:
                return false;
        }
    }

    /** Convenience delegate for {@link Commands#parseDropIn}. */
    public static DropInCommand parse(String name, Map<String, Object> data) {
        return Commands.parseDropIn(name, data);
    }

    static String strValue(Map<String, Object> map, String key) {
        return WireJson.asString(map.get(key));
    }
}
