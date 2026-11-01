package musegadget.noise;

import java.util.Objects;

/** Aborts a stream (Go: Reset). */
public class Reset {
    public ResetCode code;
    public String reason;

    public Reset() {
        this(ResetCode.UNSPECIFIED, "");
    }

    public Reset(ResetCode code, String reason) {
        this.code = code;
        this.reason = reason;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Reset r)) {
            return false;
        }
        return code == r.code && Objects.equals(reason, r.reason);
    }

    @Override
    public int hashCode() {
        return Objects.hash(code, reason);
    }

    @Override
    public String toString() {
        return "Reset{code=" + code + ", reason=" + reason + "}";
    }
}
