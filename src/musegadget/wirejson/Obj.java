package musegadget.wirejson;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * A JSON object with deterministic, insertion-ordered keys. Mirrors
 * wirejson.Obj in the Go port: Set replaces in place, preserving
 * first-insertion order.
 */
public final class Obj implements Iterable<Obj.Pair> {
    public static final class Pair {
        public final String key;
        public Object value;

        public Pair(String key, Object value) {
            this.key = key;
            this.value = value;
        }
    }

    private final List<Pair> pairs = new ArrayList<>();

    public Obj() {
    }

    public Obj set(String key, Object value) {
        for (Pair p : pairs) {
            if (p.key.equals(key)) {
                p.value = value;
                return this;
            }
        }
        pairs.add(new Pair(key, value));
        return this;
    }

    /** Returns the value for key, or null if absent (check with {@link #has}). */
    public Object get(String key) {
        for (Pair p : pairs) {
            if (p.key.equals(key)) {
                return p.value;
            }
        }
        return null;
    }

    public boolean has(String key) {
        for (Pair p : pairs) {
            if (p.key.equals(key)) {
                return true;
            }
        }
        return false;
    }

    public int size() {
        return pairs.size();
    }

    public List<Pair> pairs() {
        return pairs;
    }

    @Override
    public Iterator<Pair> iterator() {
        return pairs.iterator();
    }
}
