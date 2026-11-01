package musegadget.executor;

/** A named parameter spec, in declaration order. */
public final class Param {
    public final String name;
    public final ParamSpec spec;

    public Param(String name, ParamSpec spec) {
        this.name = name;
        this.spec = spec;
    }
}
