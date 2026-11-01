package musegadget.noise;

import java.util.Arrays;

/** Continues a request or response stream (Go: BodyChunk). */
public class BodyChunk {
    public byte[] data;
    public boolean endBody;

    public BodyChunk() {
        this(null, false);
    }

    public BodyChunk(byte[] data, boolean endBody) {
        this.data = data == null ? null : data.clone();
        this.endBody = endBody;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof BodyChunk c)) {
            return false;
        }
        return Arrays.equals(data, c.data) && endBody == c.endBody;
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(data) + Boolean.hashCode(endBody);
    }

    @Override
    public String toString() {
        return "BodyChunk{data=" + Arrays.toString(data) + ", endBody=" + endBody + "}";
    }
}
