package admin;

import java.util.List;

/**
 * An action that is not done, and the answer that says so (P24-7a): an HTTP status and a fixed code. The message is
 * the code, so nothing from the request can reach a log or a body through it.
 */
public final class Refused extends RuntimeException {

    private final int status;
    private final String code;
    private final String field;
    private final boolean rule;
    /** Which values stand in the way, by name; empty for most refusals. */
    private final List<String> values;

    private Refused(int status, String code, String field, boolean rule) {
        this(status, code, field, rule, List.of());
    }

    private Refused(int status, String code, String field, boolean rule, List<String> values) {
        super(code, null, false, false);
        this.values = values;
        this.status = status;
        this.code = code;
        this.field = field;
        this.rule = rule;
    }

    /** A rule forbids it now: 409. */
    public static Refused conflict(String code) {
        return new Refused(409, code, null, true);
    }

    /** A participant still holds something: 409 naming what. */
    static Refused notZero(List<String> values) {
        return new Refused(409, "NOT_ZERO", null, true, List.copyOf(values));
    }

    /** The refusal a unique index makes when two requests race past the same check; null for any other failure. */
    public static Refused of(String constraint) {
        if (constraint == null) return null;
        return switch (constraint) {
            case "participant_name_unique" -> conflict("NAME_IN_USE");
            case "trader_email_unique" -> conflict("EMAIL_IN_USE");
            case "ledger_entry_request_id" -> conflict("REQUEST_ID_REUSED");
            default -> null;
        };
    }

    /** Not this caller's to do: 403. */
    public static Refused forbidden() {
        return new Refused(403, "FORBIDDEN", null, true);
    }

    /** No such thing: 404. */
    public static Refused notFound() {
        return new Refused(404, "NOT_FOUND", null, false);
    }

    /** It exists, in another firm: the same 404, but an attempt worth a row in the audit. */
    static Refused foreign() {
        return new Refused(404, "NOT_FOUND", null, true);
    }

    /** A value outside its bounds, or not usable: 400 naming the field. */
    public static Refused outOfBounds(String field) {
        return new Refused(400, "OUT_OF_BOUNDS", field, false);
    }

    /** A body, parameter or field that is not what the route takes: 400. */
    public static Refused badRequest(String field) {
        return new Refused(400, "BAD_REQUEST", field, false);
    }

    /** A body field the route does not take: 400, without echoing its name. */
    static Refused unknownField() {
        return new Refused(400, "UNKNOWN_FIELD", null, false);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    /** The field at fault, or null. */
    public String field() {
        return field;
    }

    public List<String> values() {
        return values;
    }

    /** Whether a rule refused it, which is audited; bad input and an unknown id are only answered. */
    public boolean rule() {
        return rule;
    }
}
