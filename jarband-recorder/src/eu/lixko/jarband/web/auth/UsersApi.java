package eu.lixko.jarband.web.auth;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.Methods;
import io.undertow.util.StatusCodes;

/**
 * Key management for keys with the delegate grant, mounted at {@code /airband/api/users}.
 * A key manages only the keys below it and can only hand out what it has itself. Any key may
 * rotate its own key. Request bodies are form-encoded; answers are JSON.
 *
 * <ul>
 *   <li>{@code GET  /airband/api/users}: the caller and every key below it</li>
 *   <li>{@code POST /airband/api/users}: a new key under the caller
 *       ({@code label}, {@code channel}… or {@code channel=*}, {@code history}, {@code waterfall},
 *       {@code marks}, {@code delegate}); answers with the new key, shown only this once</li>
 *   <li>{@code POST /airband/api/users/update}: {@code id} plus any of {@code label},
 *       {@code disabled}, and the grants (all grant fields together, given by {@code grants=1})</li>
 *   <li>{@code POST /airband/api/users/rotate}: {@code id}; answers with the new key</li>
 * </ul>
 */
public final class UsersApi implements HttpHandler {
    private static final int MAX_LABEL_LENGTH = 100;
    private static final int MAX_BODY_LENGTH = 64 * 1024;

    private final WebAuth auth;

    public UsersApi(WebAuth auth) {
        this.auth = auth;
    }

    @Override
    public void handleRequest(HttpServerExchange exchange) {
        if (!auth.enabled()) {
            error(exchange, StatusCodes.NOT_FOUND, "Authentication is off");
            return;
        }
        Principal caller = WebAuth.principal(exchange);
        String action = exchange.getRelativePath();
        if (exchange.getRequestMethod().equals(Methods.GET) && (action.isEmpty() || action.equals("/"))) {
            if (WebAuth.require(exchange, caller.grants().delegate())) {
                list(exchange, caller);
            }
            return;
        }
        if (!exchange.getRequestMethod().equals(Methods.POST)) {
            exchange.setStatusCode(StatusCodes.METHOD_NOT_ALLOWED);
            return;
        }
        exchange.getRequestReceiver().receiveFullString((ex, body) -> {
            try {
                if (body.length() > MAX_BODY_LENGTH) {
                    throw new IllegalArgumentException("Request too large");
                }
                Map<String, List<String>> form = parseForm(body);
                switch (action) {
                    case "", "/" -> create(ex, caller, form);
                    case "/update" -> update(ex, caller, form);
                    case "/rotate" -> rotate(ex, caller, form);
                    default -> error(ex, StatusCodes.NOT_FOUND, "Unknown action");
                }
            } catch (SecurityException e) {
                auth.audit(ex, "key_denied", caller, AuditLog.details("request", action.isEmpty() ? "/" : action,
                        "target", first(form(body), "id"), "reason", e.getMessage()));
                error(ex, StatusCodes.FORBIDDEN, e.getMessage());
            } catch (IllegalArgumentException e) {
                error(ex, StatusCodes.BAD_REQUEST, e.getMessage());
            } catch (IOException e) {
                error(ex, StatusCodes.INTERNAL_SERVER_ERROR, "Failed to save the keys: " + e.getMessage());
            }
        }, StandardCharsets.UTF_8);
    }

    private void list(HttpServerExchange exchange, Principal caller) {
        KeyStore store = auth.store();
        StringBuilder json = new StringBuilder(1024);
        json.append("{\"self\":");
        appendUser(json, store.user(caller.userId()));
        json.append(",\"users\":[");
        int count = 0;
        for (KeyStore.User user : store.users()) {
            if (store.isBelow(user.id(), caller.userId())) {
                if (count++ > 0) json.append(',');
                appendUser(json, user);
            }
        }
        json.append("]}");
        send(exchange, json.toString());
    }

    private void create(HttpServerExchange exchange, Principal caller, Map<String, List<String>> form)
            throws IOException {
        requireDelegate(caller);
        Grants grants = grants(form);
        requireWithin(grants, caller);
        String label = label(form, "");
        KeyStore.Created created = auth.store().create(caller.userId(), label, grants);
        auth.audit(exchange, "key_create", caller, AuditLog.details(
                "target", created.id(), "label", label, "grants", AuditLog.describe(grants)));
        send(exchange, "{\"id\":\"" + escape(created.id()) + "\",\"key\":\"" + created.key() + "\"}");
    }

    private void update(HttpServerExchange exchange, Principal caller, Map<String, List<String>> form)
            throws IOException {
        requireDelegate(caller);
        String id = managedId(form, caller, false);
        Grants grants = null;
        if (flag(form, "grants")) {
            grants = grants(form);
            requireWithin(grants, caller);
        }
        String disabled = first(form, "disabled");
        String label = label(form, null);
        Boolean disabledFlag = disabled == null ? null : flag(form, "disabled");
        KeyStore.User before = auth.store().user(id);
        auth.store().update(id, label, disabledFlag, grants);
        String action = disabledFlag == null || disabledFlag == before.disabled() ? "key_update"
                : disabledFlag ? "key_disable" : "key_enable";
        auth.audit(exchange, action, caller, AuditLog.details(
                "target", id,
                "label", label == null || label.equals(before.label()) ? null : before.label() + " -> " + label,
                "grants", grants == null || grants.equals(before.grants()) ? null
                        : AuditLog.describe(before.grants()) + " -> " + AuditLog.describe(grants)));
        send(exchange, "{\"updated\":\"" + escape(id) + "\"}");
    }

    private void rotate(HttpServerExchange exchange, Principal caller, Map<String, List<String>> form)
            throws IOException {
        String id = managedId(form, caller, true);
        if (!id.equals(caller.userId())) {
            requireDelegate(caller);
        }
        String key = auth.store().rotate(id);
        auth.audit(exchange, "key_rotate", caller, AuditLog.details("target", id));
        if (id.equals(caller.userId())) {
            // Keep this browser signed in with the new key.
            WebAuth.setCookie(exchange, key);
        }
        send(exchange, "{\"id\":\"" + escape(id) + "\",\"key\":\"" + key + "\"}");
    }

    private String managedId(Map<String, List<String>> form, Principal caller, boolean selfAllowed) {
        String id = first(form, "id");
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("An id is needed");
        }
        boolean self = id.equals(caller.userId());
        if ((self && !selfAllowed) || (!self && !auth.store().isBelow(id, caller.userId()))) {
            throw new SecurityException("Not your key: " + id);
        }
        return id;
    }

    private static void requireDelegate(Principal caller) {
        if (!caller.grants().delegate()) {
            throw new SecurityException("This key can't create or manage keys");
        }
    }

    private static void requireWithin(Grants grants, Principal caller) {
        if (!grants.isSubsetOf(caller.grants())) {
            throw new SecurityException("You can't grant more than your own key has");
        }
    }

    private static Grants grants(Map<String, List<String>> form) {
        List<String> channels = form.getOrDefault("channel", List.of());
        Set<String> names = new HashSet<>();
        boolean all = false;
        for (String channel : channels) {
            String name = channel.strip();
            if (name.equals("*")) {
                all = true;
            } else if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return new Grants(all ? null : names, flag(form, "history"), flag(form, "waterfall"),
                flag(form, "marks"), flag(form, "delegate"));
    }

    private static String label(Map<String, List<String>> form, String fallback) {
        String label = first(form, "label");
        if (label == null) {
            return fallback;
        }
        label = label.strip();
        if (label.length() > MAX_LABEL_LENGTH) {
            throw new IllegalArgumentException("The label is longer than " + MAX_LABEL_LENGTH + " characters");
        }
        return label;
    }

    private static boolean flag(Map<String, List<String>> form, String name) {
        String value = first(form, name);
        return value != null && (value.equals("1") || value.equalsIgnoreCase("true") || value.equals("on"));
    }

    private static String first(Map<String, List<String>> form, String name) {
        List<String> values = form.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static Map<String, List<String>> form(String body) {
        try {
            return parseForm(body);
        } catch (IllegalArgumentException e) {
            return Map.of();
        }
    }

    static Map<String, List<String>> parseForm(String body) {
        Map<String, List<String>> form = new HashMap<>();
        for (String pair : body.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            form.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
        return form;
    }

    private void appendUser(StringBuilder json, KeyStore.User user) {
        Grants grants = user.grants();
        json.append("{\"id\":\"").append(escape(user.id())).append('"');
        if (user.parentId() != null) {
            json.append(",\"parent\":\"").append(escape(user.parentId())).append('"');
        }
        json.append(",\"label\":\"").append(escape(user.label())).append('"');
        if (user.created() != null) {
            json.append(",\"created\":\"").append(user.created()).append('"');
        }
        json.append(",\"disabled\":").append(user.disabled())
                // False when an ancestor is disabled, even if this key is not.
                .append(",\"active\":").append(auth.store().effectiveGrants(user.id()) != null)
                .append(",\"channels\":[");
        List<String> channels = grants.channelList();
        for (int i = 0; i < channels.size(); i++) {
            if (i > 0) json.append(',');
            json.append('"').append(escape(channels.get(i))).append('"');
        }
        json.append("],\"history\":").append(grants.history())
                .append(",\"waterfall\":").append(grants.waterfall())
                .append(",\"marks\":").append(grants.marks())
                .append(",\"delegate\":").append(grants.delegate())
                .append('}');
    }

    private static void send(HttpServerExchange exchange, String json) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json; charset=utf-8");
        exchange.getResponseSender().send(json);
    }

    private static void error(HttpServerExchange exchange, int status, String message) {
        exchange.setStatusCode(status);
        send(exchange, "{\"error\":\"" + escape(message == null ? "" : message) + "\"}");
    }

    static String escape(String input) {
        StringBuilder out = new StringBuilder(input.length() + 8);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }
}
