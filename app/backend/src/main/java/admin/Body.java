package admin;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Iterator;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Strict reading of a POST body (P24-7a): a field the route does not take, a missing one, a wrong type or a value out
 * of its bounds is a 400, and nothing is rounded or defaulted. Text is stripped of surrounding space and may hold no
 * control character. An unknown field's name is never echoed.
 */
public final class Body {

    private static final Pattern EMAIL = Pattern.compile("[^@]+@[^@]+");
    private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9.]{1,8}");

    private final JsonNode node;

    /** @throws Refused 400 UNKNOWN_FIELD for a field not in {@code allowed}, which includes any sponsor (g) */
    public Body(JsonNode node, Set<String> allowed) {
        if (node == null || !node.isObject()) throw Refused.badRequest(null);
        for (Iterator<String> names = node.fieldNames(); names.hasNext(); ) {
            if (!allowed.contains(names.next())) throw Refused.unknownField();
        }
        this.node = node;
    }

    private JsonNode present(String field) {
        JsonNode n = node.get(field);
        return n == null || n.isNull() ? null : n;
    }

    /** A required text of 1 to {@code max} characters. */
    public String text(String field, int max) {
        String s = optionalText(field, max);
        if (s == null) throw Refused.badRequest(field);
        return s;
    }

    /** As {@link #text}, or null when absent or null. */
    public String optionalText(String field, int max) {
        JsonNode n = present(field);
        if (n == null) return null;
        if (!n.isTextual()) throw Refused.badRequest(field);
        String s = n.textValue().strip();
        if (s.isEmpty() || s.length() > max) throw Refused.outOfBounds(field);
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.SURROGATE) throw Refused.badRequest(field);
            i += Character.charCount(cp);
        }
        return s;
    }

    /** An email of 3 to 254 characters, or null when absent or null. */
    public String optionalEmail(String field) {
        String s = optionalText(field, 254);
        if (s == null) return null;
        if (s.length() < 3 || !EMAIL.matcher(s).matches()
                || s.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) {
            throw Refused.outOfBounds(field);
        }
        return s;
    }

    public String email(String field) {
        String s = optionalEmail(field);
        if (s == null) throw Refused.badRequest(field);
        return s;
    }

    /** One of {@code values}. */
    public String oneOf(String field, Set<String> values) {
        String s = text(field, 64);
        if (!values.contains(s)) throw Refused.outOfBounds(field);
        return s;
    }

    public boolean bool(String field) {
        Boolean b = optionalBool(field);
        if (b == null) throw Refused.badRequest(field);
        return b;
    }

    public Boolean optionalBool(String field) {
        JsonNode n = present(field);
        if (n == null) return null;
        if (!n.isBoolean()) throw Refused.badRequest(field);
        return n.booleanValue();
    }

    /** A whole number, or null when absent or null. */
    public Long optionalLong(String field) {
        JsonNode n = present(field);
        if (n == null) return null;
        if (!n.isIntegralNumber()) throw Refused.badRequest(field);
        if (!n.canConvertToLong()) throw Refused.outOfBounds(field);
        return n.longValue();
    }

    /** A whole number from {@code min} to {@code max}. */
    public long number(String field, long min, long max) {
        Long v = optionalLong(field);
        if (v == null) throw Refused.badRequest(field);
        if (v < min || v > max) throw Refused.outOfBounds(field);
        return v;
    }

    public String symbol(String field) {
        String s = text(field, 8);
        if (!SYMBOL.matcher(s).matches()) throw Refused.outOfBounds(field);
        return s;
    }

    /** A UUID in its usual 36-character form. */
    public UUID uuid(String field) {
        String s = text(field, 36);
        try {
            UUID id = UUID.fromString(s);
            if (id.toString().equalsIgnoreCase(s)) return id;
        } catch (IllegalArgumentException e) {
            // answered below
        }
        throw Refused.badRequest(field);
    }

    /** A nested object holding only {@code allowed}, or null when absent or null. */
    public Body optionalObject(String field, Set<String> allowed) {
        JsonNode n = present(field);
        return n == null ? null : new Body(n, allowed);
    }

    /** The five limits. Every one must be named, so a forgotten field cannot clear a limit; null has its meaning. */
    public LimitRules.Limits limits() {
        Long[] values = new Long[LimitRules.FIELDS.length];
        for (int i = 0; i < values.length; i++) {
            if (!node.has(LimitRules.FIELDS[i])) throw Refused.badRequest(LimitRules.FIELDS[i]);
            values[i] = optionalLong(LimitRules.FIELDS[i]);
        }
        return new LimitRules.Limits(values);
    }
}
