package denis.types;

import denis.util.ByteString;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * A Redis list: a ring buffer with power-of-two capacity. Pushing and popping at either end is O(1)
 * and, unlike a linked list, LINDEX / LSET / LRANGE are O(1) per element. Inserts and removals in
 * the middle shift whichever side of the ring is shorter.
 */
public final class ListValue implements Iterable<ByteString> {
    private ByteString[] items = new ByteString[8];
    private int head;
    private int size;

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    private int slot(int i) {
        return (head + i) & (items.length - 1);
    }

    private void growIfFull() {
        if (size < items.length) {
            return;
        }
        ByteString[] next = new ByteString[items.length * 2];
        for (int i = 0; i < size; i++) {
            next[i] = items[slot(i)];
        }
        items = next;
        head = 0;
    }

    public void addFirst(ByteString v) {
        growIfFull();
        head = (head - 1) & (items.length - 1);
        items[head] = v;
        size++;
    }

    public void addLast(ByteString v) {
        growIfFull();
        items[slot(size)] = v;
        size++;
    }

    public ByteString pollFirst() {
        if (size == 0) {
            return null;
        }
        ByteString v = items[head];
        items[head] = null;
        head = (head + 1) & (items.length - 1);
        size--;
        return v;
    }

    public ByteString pollLast() {
        if (size == 0) {
            return null;
        }
        int s = slot(size - 1);
        ByteString v = items[s];
        items[s] = null;
        size--;
        return v;
    }

    public ByteString get(int i) {
        if (i < 0 || i >= size) {
            throw new IndexOutOfBoundsException(i);
        }
        return items[slot(i)];
    }

    public void set(int i, ByteString v) {
        if (i < 0 || i >= size) {
            throw new IndexOutOfBoundsException(i);
        }
        items[slot(i)] = v;
    }

    /** Inserts so that the new element ends up at index i (0..size). */
    public void insert(int i, ByteString v) {
        if (i < 0 || i > size) {
            throw new IndexOutOfBoundsException(i);
        }
        if (i == 0) {
            addFirst(v);
            return;
        }
        if (i == size) {
            addLast(v);
            return;
        }
        growIfFull();
        if (i < size / 2) {
            // open a slot at the front and shift the first i elements one step left
            head = (head - 1) & (items.length - 1);
            size++;
            for (int k = 0; k < i; k++) {
                items[slot(k)] = items[slot(k + 1)];
            }
        } else {
            for (int k = size; k > i; k--) {
                items[slot(k)] = items[slot(k - 1)];
            }
            size++;
        }
        items[slot(i)] = v;
    }

    public ByteString remove(int i) {
        ByteString v = get(i);
        if (i < size / 2) {
            for (int k = i; k > 0; k--) {
                items[slot(k)] = items[slot(k - 1)];
            }
            items[head] = null;
            head = (head + 1) & (items.length - 1);
        } else {
            for (int k = i; k < size - 1; k++) {
                items[slot(k)] = items[slot(k + 1)];
            }
            items[slot(size - 1)] = null;
        }
        size--;
        return v;
    }

    public int indexOf(ByteString v) {
        for (int i = 0; i < size; i++) {
            if (items[slot(i)].equals(v)) {
                return i;
            }
        }
        return -1;
    }

    /** Keeps only indices start..end inclusive (already clamped by the caller). */
    public void trim(int start, int end) {
        if (start > end || start >= size) {
            clear();
            return;
        }
        int dropTail = size - 1 - end;
        for (int k = 0; k < dropTail; k++) {
            pollLast();
        }
        for (int k = 0; k < start; k++) {
            pollFirst();
        }
    }

    /**
     * Removes up to {@code count} elements equal to v (all of them when count is 0), scanning from the
     * tail when fromTail is set. Runs in one O(n) pass and returns how many were removed.
     */
    public int removeMatching(ByteString v, int count, boolean fromTail) {
        List<ByteString> kept = new ArrayList<>(size);
        int removed = 0;
        if (!fromTail) {
            for (int i = 0; i < size; i++) {
                ByteString e = items[slot(i)];
                if ((count == 0 || removed < count) && e.equals(v)) {
                    removed++;
                } else {
                    kept.add(e);
                }
            }
        } else {
            for (int i = size - 1; i >= 0; i--) {
                ByteString e = items[slot(i)];
                if ((count == 0 || removed < count) && e.equals(v)) {
                    removed++;
                } else {
                    kept.add(e);
                }
            }
            java.util.Collections.reverse(kept);
        }
        if (removed > 0) {
            clear();
            for (ByteString e : kept) {
                addLast(e);
            }
        }
        return removed;
    }

    public void clear() {
        items = new ByteString[8];
        head = 0;
        size = 0;
    }

    @Override
    public Iterator<ByteString> iterator() {
        return new Iterator<>() {
            int i;

            @Override
            public boolean hasNext() {
                return i < size;
            }

            @Override
            public ByteString next() {
                if (i >= size) {
                    throw new NoSuchElementException();
                }
                return items[slot(i++)];
            }
        };
    }
}
