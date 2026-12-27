package denis.util;

/**
 * Glob-style pattern matching with the same rules Redis uses for KEYS, SCAN MATCH and PSUBSCRIBE:
 * {@code *} any run of bytes, {@code ?} one byte, {@code [abc]} / {@code [^a]} / {@code [a-z]} byte classes,
 * and {@code \} to escape the next byte.
 */
public final class Glob {
    private Glob() {
    }

    public static boolean match(byte[] pattern, byte[] string) {
        return match(pattern, 0, string, 0, 0);
    }

    public static boolean match(ByteString pattern, ByteString string) {
        return match(pattern.bytes(), string.bytes());
    }

    /** True when the pattern is a literal "*", which lets callers skip matching altogether. */
    public static boolean matchesAll(byte[] pattern) {
        return pattern.length == 1 && pattern[0] == '*';
    }

    private static boolean match(byte[] p, int pi, byte[] s, int si, int depth) {
        if (depth > 1000) {
            return false; // pathological pattern: refuse rather than blow the stack
        }
        int pn = p.length;
        int sn = s.length;
        while (pi < pn && si < sn) {
            switch (p[pi]) {
                case '*' -> {
                    while (pi + 1 < pn && p[pi + 1] == '*') {
                        pi++;
                    }
                    if (pi + 1 == pn) {
                        return true;
                    }
                    while (si < sn) {
                        if (match(p, pi + 1, s, si, depth + 1)) {
                            return true;
                        }
                        si++;
                    }
                    return false;
                }
                case '?' -> si++;
                case '[' -> {
                    pi++;
                    boolean not = pi < pn && p[pi] == '^';
                    if (not) {
                        pi++;
                    }
                    boolean matched = false;
                    while (true) {
                        if (pi >= pn) {
                            pi--; // unterminated class: treat the end of the pattern as ']'
                            break;
                        }
                        if (p[pi] == '\\' && pi + 1 < pn) {
                            pi++;
                            if (p[pi] == s[si]) {
                                matched = true;
                            }
                        } else if (p[pi] == ']') {
                            break;
                        } else if (pn - pi >= 3 && p[pi + 1] == '-') {
                            int lo = p[pi] & 0xFF;
                            int hi = p[pi + 2] & 0xFF;
                            int c = s[si] & 0xFF;
                            if (lo > hi) {
                                int t = lo;
                                lo = hi;
                                hi = t;
                            }
                            pi += 2;
                            if (c >= lo && c <= hi) {
                                matched = true;
                            }
                        } else if (p[pi] == s[si]) {
                            matched = true;
                        }
                        pi++;
                    }
                    if (not) {
                        matched = !matched;
                    }
                    if (!matched) {
                        return false;
                    }
                    si++;
                }
                case '\\' -> {
                    if (pi + 1 < pn) {
                        pi++;
                    }
                    if (p[pi] != s[si]) {
                        return false;
                    }
                    si++;
                }
                default -> {
                    if (p[pi] != s[si]) {
                        return false;
                    }
                    si++;
                }
            }
            pi++;
            if (si == sn) {
                while (pi < pn && p[pi] == '*') {
                    pi++;
                }
                break;
            }
        }
        return pi == pn && si == sn;
    }
}
