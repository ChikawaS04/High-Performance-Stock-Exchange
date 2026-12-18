package http;

import java.util.List;

/**
 * One {@code /auth} request, copied off the Netty event loop before the request object is released (P24-2). Holds
 * no Netty type.
 *
 * @param method      the HTTP method name
 * @param path        the path without its query string
 * @param origin      the {@code Origin} header, or null
 * @param contentType the {@code Content-Type} header, or null
 * @param cookies     every {@code Cookie} header value, in order
 * @param body        the body bytes, or null when it was larger than {@link #MAX_BODY_BYTES} (and was not copied)
 * @param clientKey   who the client is, by the same trusted-proxy rule as the WebSocket port's limits
 */
public record AuthRequest(String method, String path, String origin, String contentType, List<String> cookies,
                          byte[] body, String clientKey) {

    /** Bodies above this are refused with 413. */
    public static final int MAX_BODY_BYTES = 4_096;

    public AuthRequest {
        cookies = List.copyOf(cookies);
    }

    @Override
    public String toString() {
        return "AuthRequest[" + method + " " + path + " from " + clientKey + "]";
    }
}
