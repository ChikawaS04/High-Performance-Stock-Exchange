package http;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * What an {@code /auth} route answers (P24-2): a status, a JSON body (empty for 204), a {@code Retry-After} in
 * seconds (0 for none), the {@code Set-Cookie} values, and an {@code Allow} value for a 405 (null otherwise). The
 * router adds {@code Cache-Control: no-store} to every one. Error bodies are fixed and never echo the request.
 */
public record AuthResponse(int status, byte[] body, int retryAfterSeconds, List<String> setCookies, String allow) {

    public static final AuthResponse NOT_FOUND = error(404, "NOT_FOUND");
    public static final AuthResponse BAD_REQUEST = error(400, "BAD_REQUEST");
    public static final AuthResponse FORBIDDEN = error(403, "FORBIDDEN");
    public static final AuthResponse TOO_LARGE = error(413, "PAYLOAD_TOO_LARGE");
    public static final AuthResponse INTERNAL = error(500, "INTERNAL");
    public static final AuthResponse BUSY = new AuthResponse(503, bytes("BUSY"), 1, List.of(), null);
    public static final AuthResponse DATABASE_UNAVAILABLE =
            new AuthResponse(503, bytes("DATABASE_UNAVAILABLE"), 5, List.of(), null);

    public AuthResponse {
        setCookies = List.copyOf(setCookies);
    }

    static AuthResponse error(int status, String code) {
        return new AuthResponse(status, bytes(code), 0, List.of(), null);
    }

    static AuthResponse error(int status, String code, List<String> setCookies) {
        return new AuthResponse(status, bytes(code), 0, setCookies, null);
    }

    static AuthResponse rateLimited(int retryAfterSeconds) {
        return new AuthResponse(429, bytes("RATE_LIMITED"), retryAfterSeconds, List.of(), null);
    }

    static AuthResponse methodNotAllowed(String allow) {
        return new AuthResponse(405, bytes("METHOD_NOT_ALLOWED"), 0, List.of(), allow);
    }

    private static byte[] bytes(String code) {
        return ("{\"error\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    /** Never shows a cookie value. */
    @Override
    public String toString() {
        return "AuthResponse[" + status + ", " + setCookies.size() + " cookies]";
    }
}
