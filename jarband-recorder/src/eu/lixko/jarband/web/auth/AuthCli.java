package eu.lixko.jarband.web.auth;

import java.nio.file.Path;

/**
 * Key management from the shell, for when no key with the delegate grant is at hand. A running
 * server picks the change up within a second.
 *
 * <pre>
 * java -cp jarband-airband-recorder.jar eu.lixko.jarband.web.auth.AuthCli web-keys.toml list
 * ... add-root [label]     a new root key with every grant
 * ... rotate &lt;id&gt;           a new key for the user; the old one stops working
 * ... disable &lt;id&gt; | enable &lt;id&gt;
 * </pre>
 */
public final class AuthCli {
    private AuthCli() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            usage();
            return;
        }
        KeyStore store = new KeyStore(Path.of(args[0]));
        AuditLog audit = AuditLog.beside(store.file());
        String who = "cli:" + System.getProperty("user.name");
        String command = args[1];
        String argument = args.length > 2 ? args[2] : null;
        switch (command) {
            case "list" -> {
                for (KeyStore.User user : store.users()) {
                    Grants grants = user.grants();
                    System.out.printf("%s  parent=%s  %s%s  channels=%s%s%s%s%s  \"%s\"%n",
                            user.id(), user.parentId() == null ? "-" : user.parentId(),
                            user.disabled() ? "DISABLED" : "enabled",
                            !user.disabled() && store.effectiveGrants(user.id()) == null ? " (ancestor disabled)" : "",
                            String.join(",", grants.channelList()),
                            grants.history() ? " history" : "",
                            grants.waterfall() ? " waterfall" : "",
                            grants.marks() ? " marks" : "",
                            grants.delegate() ? " delegate" : "",
                            user.label());
                }
            }
            case "add-root" -> {
                KeyStore.Created created = store.create(null, argument == null ? "root" : argument, Grants.ALL);
                audit.log("key_create", null, who, AuditLog.details("target", created.id(),
                        "label", argument == null ? "root" : argument, "grants", AuditLog.describe(Grants.ALL)));
                System.out.println(created.id() + " " + created.key());
            }
            case "rotate" -> {
                System.out.println(require(argument) + " " + store.rotate(argument));
                audit.log("key_rotate", null, who, AuditLog.details("target", argument));
            }
            case "disable" -> {
                store.update(require(argument), null, true, null);
                audit.log("key_disable", null, who, AuditLog.details("target", argument));
            }
            case "enable" -> {
                store.update(require(argument), null, false, null);
                audit.log("key_enable", null, who, AuditLog.details("target", argument));
            }
            default -> usage();
        }
    }

    private static String require(String id) {
        if (id == null) {
            throw new IllegalArgumentException("A user id is needed");
        }
        return id;
    }

    private static void usage() {
        System.err.println("usage: AuthCli <keys.toml> list | add-root [label] | rotate <id> | disable <id> | enable <id>");
    }
}
