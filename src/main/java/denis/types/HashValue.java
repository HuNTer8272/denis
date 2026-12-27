package denis.types;

import denis.util.ByteString;

import java.util.HashMap;

/** A Redis hash: field to value. A named type so WRONGTYPE checks can tell it apart from other values. */
public final class HashValue extends HashMap<ByteString, ByteString> {
    private static final long serialVersionUID = 1L;
}
