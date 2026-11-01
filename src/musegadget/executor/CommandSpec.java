package musegadget.executor;

import java.util.List;

import musegadget.wirejson.Obj;

/** One entry of commands_v2, mirroring executor.CommandSpec in Go. */
public final class CommandSpec {
    public final String description;
    public final List<Param> required;
    public final List<Param> optional;
    /** Null when the spec has no timeout_ms key. */
    public final Integer timeoutMs;

    public CommandSpec(String description, List<Param> required, List<Param> optional, Integer timeoutMs) {
        this.description = description;
        this.required = required == null ? List.of() : List.copyOf(required);
        this.optional = optional == null ? List.of() : List.copyOf(optional);
        this.timeoutMs = timeoutMs;
    }

    static Obj paramsObj(List<Param> params) {
        Obj obj = new Obj();
        for (Param p : params) {
            obj.set(p.name, new Obj()
                    .set("type", p.spec.type)
                    .set("description", p.spec.description));
        }
        return obj;
    }

    /** Renders the spec in the reference's key order. */
    public Obj toObj() {
        Obj obj = new Obj()
                .set("description", description)
                .set("required", paramsObj(required))
                .set("optional", paramsObj(optional));
        if (timeoutMs != null) {
            obj.set("timeout_ms", timeoutMs.longValue());
        }
        return obj;
    }
}
