package eu.lixko.jarband.web.auth;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.Cookie;
import io.undertow.util.AttachmentKey;
import io.undertow.util.Headers;
import io.undertow.util.HttpString;
import io.undertow.util.Methods;
import io.undertow.util.StatusCodes;
import io.undertow.websockets.spi.WebSocketHttpExchange;

/**
 * Puts every web route behind a key. The browser holds the key itself in an HttpOnly cookie,
 * so a restart keeps people signed in and rotating or disabling a key takes effect on the next
 * request. Anonymous visitors only get the sign-in page.
 *
 * <p>The cookie is {@code SameSite=Lax}: following a bookmark from another site still signs in,
 * but other sites cannot make the browser use the cookie for anything else. Pages on a sibling
 * subdomain count as the same site, though; for a domain shared with other content, setting
 * {@code web.public_origin} also requires requests that change something and WebSocket
 * upgrades to come from that origin.
 */
public final class WebAuth {
    public static final String COOKIE = "jb_key";
    private static final String COOKIE_PATH = "/airband";
    private static final int COOKIE_MAX_AGE_SECONDS = 400 * 24 * 3600;
    private static final String LOGIN_PATH = "/airband/login";
    /** Fetched by the UI on page load and after a socket drops; used as the session-start hook. */
    private static final String ME_PATH = "/airband/api/me";
    private static final int MAX_KEY_LENGTH = 256;
    private static final AttachmentKey<Principal> PRINCIPAL = AttachmentKey.create(Principal.class);
    private static final HttpString X_REAL_IP = new HttpString("X-Real-IP");

    private final KeyStore store;
    private final String publicOrigin;
    private final List<Cidr> trustedProxies;
    private final AuditLog audit;
    /** Last client IP per key id. In memory only: the first sight of each key after start is logged. */
    private final Map<String, String> lastIp = new ConcurrentHashMap<>();

    /**
     * @param store        the keys, or {@code null} to let everyone in with every grant; only for a
     *                     server that listens on loopback
     * @param publicOrigin the scheme, host and port the browser sees through the reverse proxy,
     *                     such as {@code https://airband.example}; blank to skip the Origin check
     * @param trustedProxies IPs or CIDRs of reverse proxies whose forwarding headers are believed,
     *                     in addition to loopback
     */
    public WebAuth(KeyStore store, String publicOrigin, List<String> trustedProxies) {
        this.store = store;
        this.audit = store == null ? null : AuditLog.beside(store.file());
        this.publicOrigin = normalizeOrigin(publicOrigin);
        var proxies = new ArrayList<Cidr>();
        for (String proxy : trustedProxies) {
            proxies.add(Cidr.parse(proxy));
        }
        this.trustedProxies = List.copyOf(proxies);
    }

    /**
     * Opens the key store, or refuses to run without one unless the server only listens on
     * loopback. Makes and reports a root key the first time.
     */
    public static WebAuth open(boolean enabled, Path keyFile, String publicOrigin, List<String> trustedProxies,
            String listenHost) throws IOException {
        if (!enabled) {
            if (!isLoopback(listenHost)) {
                throw new IllegalArgumentException("web.auth = false is only allowed when web.host is loopback, not "
                        + listenHost);
            }
            System.err.println("Airband web: authentication is OFF; every visitor has every grant");
            return new WebAuth(null, publicOrigin, trustedProxies);
        }
        KeyStore store = new KeyStore(keyFile);
        Path rootKey = store.bootstrapIfEmpty();
        if (rootKey != null) {
            AuditLog.beside(keyFile).log("root_bootstrap", store.users().get(0).id(), "local",
                    AuditLog.details("key_file", rootKey));
            System.out.println("Airband web: created a root key in " + rootKey
                    + " -- sign in with it, then delete that file");
        }
        System.out.printf("Airband web: %,d keys from %s%n", store.users().size(), store.file());
        return new WebAuth(store, publicOrigin, trustedProxies);
    }

    private static boolean isLoopback(String host) {
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    public boolean enabled() {
        return store != null;
    }

    /** Records an action; does nothing when authentication is off. */
    public void audit(HttpServerExchange exchange, String action, Principal principal, Map<String, ?> details) {
        audit(exchange, clientIp(exchange), action, principal, details);
    }

    private void audit(HttpServerExchange exchange, String ip, String action, Principal principal, Map<String, ?> details) {
        if (audit != null) {
            audit.log(action, principal == null ? null : principal.userId(), ip, details);
        }
    }

    /**
     * The client's address. Requests from loopback or {@code web.trusted_proxies} use the
     * forwarding headers: {@code X-Forwarded-For} is walked from the right past trusted hops, so
     * the result is the address the outermost trusted proxy saw; without it, {@code X-Real-IP}.
     * From anywhere else the headers could say anything, so the socket address is used.
     */
    public String clientIp(HttpServerExchange exchange) {
        var source = exchange.getSourceAddress();
        if (source == null || source.getAddress() == null) {
            return "unknown";
        }
        InetAddress direct = source.getAddress();
        if (!trusted(direct)) {
            return direct.getHostAddress();
        }
        String forwarded = String.join(",", exchange.getRequestHeaders().get(Headers.X_FORWARDED_FOR) == null
                ? List.of() : exchange.getRequestHeaders().get(Headers.X_FORWARDED_FOR));
        String[] hops = forwarded.split(",");
        String client = null;
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = hops[i].strip();
            if (hop.isEmpty()) {
                continue;
            }
            client = hop;
            InetAddress address = literal(hop);
            if (address == null || !trusted(address)) {
                break;
            }
        }
        if (client == null) {
            client = exchange.getRequestHeaders().getFirst(X_REAL_IP);
        }
        return client == null || client.isBlank() ? direct.getHostAddress() : client.strip();
    }

    private boolean trusted(InetAddress address) {
        if (address.isLoopbackAddress()) {
            return true;
        }
        for (Cidr proxy : trustedProxies) {
            if (proxy.contains(address)) {
                return true;
            }
        }
        return false;
    }

    /** An IP literal, or {@code null} for anything else; never a DNS lookup. */
    private static InetAddress literal(String text) {
        if (text.startsWith("[") && text.endsWith("]")) {
            text = text.substring(1, text.length() - 1);
        }
        if (!text.matches("[0-9a-fA-F.:]+")) {
            return null;
        }
        try {
            return InetAddress.getByName(text);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private record Cidr(byte[] network, int bits) {
        static Cidr parse(String text) {
            String[] parts = text.strip().split("/", 2);
            InetAddress address = literal(parts[0]);
            if (address == null) {
                throw new IllegalArgumentException("web.trusted_proxies: not an IP or CIDR: " + text);
            }
            byte[] bytes = address.getAddress();
            int bits = parts.length == 2 ? Integer.parseInt(parts[1]) : bytes.length * 8;
            if (bits < 0 || bits > bytes.length * 8) {
                throw new IllegalArgumentException("web.trusted_proxies: bad prefix length: " + text);
            }
            return new Cidr(bytes, bits);
        }

        boolean contains(InetAddress address) {
            byte[] bytes = address.getAddress();
            if (bytes.length != network.length) {
                return false;
            }
            for (int bit = 0; bit < bits; bit += 8) {
                int mask = bits - bit >= 8 ? 0xff : (0xff << (8 - (bits - bit))) & 0xff;
                if (((bytes[bit / 8] ^ network[bit / 8]) & mask) != 0) {
                    return false;
                }
            }
            return true;
        }
    }

    public KeyStore store() {
        return store;
    }

    /** The principal the auth handler attached to this request. */
    public static Principal principal(HttpServerExchange exchange) {
        Principal principal = exchange.getAttachment(PRINCIPAL);
        if (principal == null) {
            throw new IllegalStateException("Request did not pass through WebAuth");
        }
        return principal;
    }

    public static Principal principal(WebSocketHttpExchange exchange) {
        Principal principal = exchange.getAttachment(PRINCIPAL);
        if (principal == null) {
            throw new IllegalStateException("WebSocket did not pass through WebAuth");
        }
        return principal;
    }

    /**
     * The connection's principal as it stands now, or {@code null} once its key was rotated,
     * disabled or deleted. Long-lived connections call this to pick up changes.
     */
    public Principal refresh(Principal principal) {
        return store == null || principal.keySha256() == null ? principal
                : store.authenticateHash(principal.keySha256());
    }

    /** Sends 403 and returns false when the request's principal lacks a grant. */
    public static boolean require(HttpServerExchange exchange, boolean granted) {
        if (!granted) {
            exchange.setStatusCode(StatusCodes.FORBIDDEN);
            exchange.endExchange();
        }
        return granted;
    }

    public HttpHandler wrap(HttpHandler next) {
        return exchange -> {
            String path = exchange.getRequestPath();
            if (path.equals(LOGIN_PATH)) {
                if (exchange.getRequestMethod().equals(Methods.GET)) {
                    LoginPage.send(exchange);
                } else if (exchange.getRequestMethod().equals(Methods.POST)) {
                    login(exchange);
                } else {
                    exchange.setStatusCode(StatusCodes.METHOD_NOT_ALLOWED);
                }
                return;
            }
            if (path.equals("/airband/logout")) {
                if (!exchange.getRequestMethod().equals(Methods.POST)) {
                    exchange.setStatusCode(StatusCodes.METHOD_NOT_ALLOWED);
                } else if (sameOrigin(exchange)) {
                    Principal leaving = store == null ? null : authenticate(exchange);
                    if (leaving != null) {
                        audit(exchange, "logout", leaving, null);
                    }
                    setCookie(exchange, "", 0);
                    exchange.setStatusCode(StatusCodes.NO_CONTENT);
                } else {
                    exchange.setStatusCode(StatusCodes.FORBIDDEN);
                }
                return;
            }
            if (path.equals("/")) {
                // Only a redirect into the app; nothing to protect.
                next.handleRequest(exchange);
                return;
            }
            if (!sameOrigin(exchange)) {
                exchange.setStatusCode(StatusCodes.FORBIDDEN);
                return;
            }
            Principal principal = store == null ? Principal.LOCAL : authenticate(exchange);
            if (principal == null) {
                denyAnonymous(exchange);
                return;
            }
            exchange.putAttachment(PRINCIPAL, principal);
            if (store != null && path.equals(ME_PATH)) {
                String ip = clientIp(exchange);
                String prev = lastIp.put(principal.userId(), ip);
                if (!ip.equals(prev)) {
                    audit(exchange, ip, "session_ip", principal, AuditLog.details(
                            "user_agent", exchange.getRequestHeaders().getFirst(Headers.USER_AGENT)));
                }
            }
            exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, "private, no-store");
            next.handleRequest(exchange);
        };
    }

    private Principal authenticate(HttpServerExchange exchange) {
        Cookie cookie = exchange.getRequestCookie(COOKIE);
        return cookie == null ? null : store.authenticate(cookie.getValue());
    }

    private void denyAnonymous(HttpServerExchange exchange) {
        String path = exchange.getRequestPath();
        boolean page = exchange.getRequestMethod().equals(Methods.GET)
                && !isWebSocketUpgrade(exchange)
                && (path.equals("/airband") || path.endsWith("/") || path.endsWith(".html"));
        if (page) {
            String nextPath = path + (exchange.getQueryString().isEmpty() ? "" : "?" + exchange.getQueryString());
            exchange.setStatusCode(StatusCodes.FOUND);
            exchange.getResponseHeaders().put(Headers.LOCATION,
                    LOGIN_PATH + "?next=" + java.net.URLEncoder.encode(nextPath, StandardCharsets.UTF_8));
        } else {
            exchange.setStatusCode(StatusCodes.UNAUTHORIZED);
        }
    }

    private void login(HttpServerExchange exchange) {
        if (!sameOrigin(exchange)) {
            exchange.setStatusCode(StatusCodes.FORBIDDEN);
            return;
        }
        exchange.getRequestReceiver().receiveFullString((ex, body) -> {
            String key = body.strip();
            Principal principal = store == null ? Principal.LOCAL
                    : key.length() > MAX_KEY_LENGTH ? null : store.authenticate(key);
            if (principal == null) {
                String ip = clientIp(ex);
                System.err.println("Airband web: rejected a sign-in from " + ip);
                audit(ex, ip, "login_failed", null,
                        AuditLog.details("user_agent", ex.getRequestHeaders().getFirst(Headers.USER_AGENT)));
                ex.setStatusCode(StatusCodes.UNAUTHORIZED);
                ex.endExchange();
                return;
            }
            if (store != null) {
                setCookie(ex, key, COOKIE_MAX_AGE_SECONDS);
                String ip = clientIp(ex);
                lastIp.put(principal.userId(), ip);
                audit(ex, ip, "login", principal, AuditLog.details(
                        "user_agent", ex.getRequestHeaders().getFirst(Headers.USER_AGENT)));
            }
            ex.setStatusCode(StatusCodes.NO_CONTENT);
            ex.endExchange();
        }, StandardCharsets.UTF_8);
    }

    static void setCookie(HttpServerExchange exchange, String key) {
        setCookie(exchange, key, COOKIE_MAX_AGE_SECONDS);
    }

    private static void setCookie(HttpServerExchange exchange, String value, int maxAgeSeconds) {
        exchange.getResponseHeaders().add(Headers.SET_COOKIE, COOKIE + "=" + value
                + "; Path=" + COOKIE_PATH + "; Max-Age=" + maxAgeSeconds
                + "; HttpOnly; Secure; SameSite=Lax");
    }

    /**
     * Whether a request may act on the cookie. Only requests that change something and WebSocket
     * upgrades are checked: a browser always sends {@code Origin} with those, and other sites
     * cannot read the answer to a plain GET.
     */
    private boolean sameOrigin(HttpServerExchange exchange) {
        if (publicOrigin.isEmpty()) {
            // Off unless configured; SameSite=Lax alone keeps other sites out.
            return true;
        }
        boolean safe = (exchange.getRequestMethod().equals(Methods.GET)
                || exchange.getRequestMethod().equals(Methods.HEAD))
                && !isWebSocketUpgrade(exchange);
        if (safe) {
            return true;
        }
        String origin = exchange.getRequestHeaders().getFirst(Headers.ORIGIN);
        if (origin == null) {
            // Not a browser, so not a page riding on someone's cookie.
            return true;
        }
        return normalizeOrigin(origin).equals(publicOrigin);
    }

    private static boolean isWebSocketUpgrade(HttpServerExchange exchange) {
        String upgrade = exchange.getRequestHeaders().getFirst(Headers.UPGRADE);
        return upgrade != null && upgrade.equalsIgnoreCase("websocket");
    }

    private static String normalizeOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(origin.strip());
            if (uri.getScheme() == null || uri.getHost() == null) {
                return origin.strip().toLowerCase(Locale.ROOT);
            }
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = port < 0 || (scheme.equals("https") && port == 443)
                    || (scheme.equals("http") && port == 80);
            return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
        } catch (IllegalArgumentException e) {
            return origin.strip().toLowerCase(Locale.ROOT);
        }
    }
}
