package eu.lixko.jarband.web.auth;

/**
 * The key behind a request, with the grants it actually has: its own grants narrowed by every
 * ancestor's, so narrowing or disabling a key also narrows or disables everything it created.
 */
public record Principal(String userId, Grants grants) {
    /** Used only when authentication is turned off for a loopback-only development server. */
    public static final Principal LOCAL = new Principal("local", Grants.ALL);
}
