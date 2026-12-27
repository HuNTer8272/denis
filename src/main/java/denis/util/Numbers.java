package denis.util;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

/** Strict number parsing and formatting that follows Redis's rules rather than Java's. */
public final class Numbers {
    private Numbers() {
    }

    /**
     * Parses a signed 64-bit integer the way Redis's string2ll does: no leading '+', no spaces,
     * no leading zeros, no overflow. Returns null when the text is not a valid integer.
     */
    public static Long parseLong(byte[] b) {
        int n = b.length;
        if (n == 0 || n > 20) {
            return null;
        }
        if (n == 1 && b[0] == '0') {
            return 0L;
        }
        int i = 0;
        boolean negative = false;
        if (b[0] == '-') {
            negative = true;
            i = 1;
            if (n == 1) {
                return null;
            }
        }
        if (b[i] < '1' || b[i] > '9') {
            return null;
        }
        long v = 0;
        for (; i < n; i++) {
            int d = b[i] - '0';
            if (d < 0 || d > 9) {
                return null;
            }
            // accumulate as a negative number so Long.MIN_VALUE fits
            if (v < (Long.MIN_VALUE + d) / 10) {
                return null;
            }
            v = v * 10 - d;
        }
        if (negative) {
            return v;
        }
        if (v == Long.MIN_VALUE) {
            return null;
        }
        return -v;
    }

    /**
     * Parses a double the way Redis does with strtod: accepts decimal and exponent forms and
     * inf/-inf/+inf, rejects NaN, whitespace and Java-only suffixes like "1d". Returns null if invalid.
     */
    public static Double parseDouble(byte[] b) {
        int n = b.length;
        if (n == 0 || n > 5000) {
            return null;
        }
        String s = new String(b, StandardCharsets.US_ASCII);
        String lower = s.toLowerCase();
        switch (lower) {
            case "inf", "+inf", "infinity", "+infinity":
                return Double.POSITIVE_INFINITY;
            case "-inf", "-infinity":
                return Double.NEGATIVE_INFINITY;
            default:
                break;
        }
        boolean digit = false;
        for (int i = 0; i < n; i++) {
            byte c = b[i];
            if (c >= '0' && c <= '9') {
                digit = true;
            } else if (c != '.' && c != 'e' && c != 'E' && c != '+' && c != '-') {
                return null;
            }
        }
        if (!digit) {
            return null;
        }
        try {
            double d = Double.parseDouble(s);
            return Double.isNaN(d) ? null : d;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Formats a double the way Redis replies with scores: shortest round-trip form,
     * integers without a fractional part, and "inf"/"-inf" for infinities.
     */
    public static String formatDouble(double d) {
        if (Double.isInfinite(d)) {
            return d > 0 ? "inf" : "-inf";
        }
        if (d == Math.rint(d) && Math.abs(d) < 1e17) {
            if (d == 0 && 1 / d < 0) {
                return "-0";
            }
            return Long.toString((long) d);
        }
        double abs = Math.abs(d);
        if (abs >= 1e-5 && abs < 1e17) {
            return new BigDecimal(Double.toString(d)).stripTrailingZeros().toPlainString();
        }
        String s = Double.toString(d); // e.g. 1.0E-7 or 1.5E20
        int e = s.indexOf('E');
        String mantissa = s.substring(0, e);
        if (mantissa.endsWith(".0")) {
            mantissa = mantissa.substring(0, mantissa.length() - 2);
        }
        String exp = s.substring(e + 1);
        String sign = exp.startsWith("-") ? "-" : "+";
        if (exp.startsWith("-")) {
            exp = exp.substring(1);
        }
        if (exp.length() < 2) {
            exp = "0" + exp;
        }
        return mantissa + "e" + sign + exp;
    }

    public static byte[] longBytes(long v) {
        return Long.toString(v).getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] doubleBytes(double d) {
        return formatDouble(d).getBytes(StandardCharsets.US_ASCII);
    }
}
