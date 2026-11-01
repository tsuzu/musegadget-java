package musegadget.executor;

/** One declared command parameter: a type and a description. */
public final class ParamSpec {
    public final String type;
    public final String description;

    public ParamSpec(String type, String description) {
        this.type = type;
        this.description = description;
    }
}
