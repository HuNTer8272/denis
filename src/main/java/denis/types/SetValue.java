package denis.types;

import denis.util.ByteString;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A Redis set: a hash index over a dense array. Membership, add and remove are O(1) like a hash set,
 * and the dense array makes SPOP / SRANDMEMBER pick a uniformly random member in O(1) and gives
 * SSCAN a cursor that stays valid while the set changes.
 */
public final class SetValue implements Iterable<ByteString> {
    private final HashMap<ByteString, Integer> index = new HashMap<>();
    private final ArrayList<ByteString> items = new ArrayList<>();

    public int size() {
        return items.size();
    }

    public boolean isEmpty() {
        return items.isEmpty();
    }

    public boolean contains(ByteString v) {
        return index.containsKey(v);
    }

    public boolean add(ByteString v) {
        if (index.containsKey(v)) {
            return false;
        }
        index.put(v, items.size());
        items.add(v);
        return true;
    }

    public boolean remove(ByteString v) {
        Integer i = index.remove(v);
        if (i == null) {
            return false;
        }
        ByteString last = items.remove(items.size() - 1);
        if (i < items.size()) {
            items.set(i, last);
            index.put(last, i);
        }
        return true;
    }

    public ByteString random() {
        if (items.isEmpty()) {
            return null;
        }
        return items.get(ThreadLocalRandom.current().nextInt(items.size()));
    }

    /** Element at a dense-array position; used by SSCAN. */
    public ByteString at(int i) {
        return items.get(i);
    }

    @Override
    public Iterator<ByteString> iterator() {
        return items.iterator();
    }
}
