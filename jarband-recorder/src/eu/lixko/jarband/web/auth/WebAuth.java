package eu.lixko.jarband.web.auth;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;

import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.Cookie;
import io.undertow.util.AttachmentKey;
import io.undertow.util.Headers;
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
    private static final int MAX_KEY_LENGTH = 256;
    private static final AttachmentKey<Principal> PRINCIPAL = AttachmentKey.create(Principal.class);

    private final KeyStore store;
    private final String publicOrigin;
    private final AuditLog audit;

    /**
     * @param store        the keys, or {@code null} to let everyone in with every grant; only for a
     *                     server that listens on loopback
     * @param publicOrigin the scheme, host and port the browser sees through the reverse proxy,
     *                     such as {@code https://airband.example}; blank to skip the Origin check
     */
    public WebAuth(KeyStore store, String publicOrigin) {
        this.store = store;
        this.audit = store == null ? null : AuditLog.beside(store.file());
        this.publicOrigin = normalizeOrigin(publicOrigin);
    }

    /**
     * Opens the key store, or refuses to run without one unless the server only listens on
     * loopback. Makes and reports a root key the first time.
     */
    public static WebAuth open(boolean enabled, Path keyFile, String publicOrigin, String listenHost)
            throws IOException {
        if (!enabled) {
            if (!isLoopback(listenHost)) {
                throw new IllegalArgumentException("web.auth = false is only allowed when web.host is loopback, not "
                        + listenHost);
            }
            System.err.println("Airband web: authentication is OFF; every visitor has every grant");
            return new WebAuth(null, publicOrigin);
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
        return new WebAuth(store, publicOrigin);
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
    public void audit(HttpServerExchange exchange, String action, Principal principal, java.util.Map<String, ?> details) {
        if (audit != null) {
            audit.log(action, principal == null ? null : principal.userId(), clientIp(exchange), details);
        }
    }

    /**
     * The client's address. Behind the reverse proxy, every request comes from the proxy, so the
     * last {@code X-Forwarded-For} entry (the one the proxy added) is used instead, but only for
     * requests from loopback: from anywhere else the header could say anything.
     */
    public static String clientIp(HttpServerExchange exchange) {
        var source = exchange.getSourceAddress();
        String direct = source == null || source.getAddress() == null ? "unknown"
                : source.getAddress().getHostAddress();
        if (source != null && source.getAddress() != null && source.getAddress().isLoopbackAddress()) {
            String forwarded = exchange.getRequestHeaders().getLast(Headers.X_FORWARDED_FOR);
            if (forwarded != null && !forwarded.isBlank()) {
                String[] hops = forwarded.split(",");
                return hops[hops.length - 1].strip();
            }
        }
        return direct;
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
                System.err.println("Airband web: rejected a sign-in from " + clientIp(ex));
                audit(ex, "login_failed", null, null);
                ex.setStatusCode(StatusCodes.UNAUTHORIZED);
                ex.endExchange();
                return;
            }
            if (store != null) {
                setCookie(ex, key, COOKIE_MAX_AGE_SECONDS);
                audit(ex, "login", principal,
                        AuditLog.details("user_agent", ex.getRequestHeaders().getFirst(Headers.USER_AGENT)));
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
