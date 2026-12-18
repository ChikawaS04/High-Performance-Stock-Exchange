package http;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** {@code AUTH_ALLOWED_ORIGINS} as one exact, case-insensitive rule for {@code /auth} and the WebSocket upgrade. */
final class AllowedOrigins {

    private final List<String> origins;

    AllowedOrigins(List<String> origins) {
        List<String> lower = new ArrayList<>(origins.size());
        for (String o : origins) lower.add(o.toLowerCase(Locale.ROOT));
        this.origins = List.copyOf(lower);
    }

    /** Whether {@code origin} is on the list. A missing one is not; what that means is the caller's rule. */
    boolean allows(String origin) {
        return origin != null && origins.contains(origin.trim().toLowerCase(Locale.ROOT));
    }
}
