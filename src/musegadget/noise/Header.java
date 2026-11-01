package musegadget.noise;

import java.util.Objects;

/** One HTTP header (Go: Header). */
public class Header {
    public String key;
    public String value;

    public Header() {
        this("", "");
    }

    public Header(String key, String value) {
        this.key = key;
        this.value = value;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Header h)) {
            return false;
        }
        return Objects.equals(key, h.key) && Objects.equals(value, h.value);
    }

    @Override
    public int hashCode() {
        return Objects.hash(key, value);
    }

    @Override
    public String toString() {
        return "Header{key=" + key + ", value=" + value + "}";
    }
}
