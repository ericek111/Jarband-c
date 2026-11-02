package eu.lixko.jarband.web.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.tomlj.MutableTomlArray;
import org.tomlj.MutableTomlTable;
import org.tomlj.Toml;
import org.tomlj.TomlArray;
import org.tomlj.TomlParseResult;
import org.tomlj.TomlTable;

/**
 * The web keys, kept in a TOML file with one {@code [[user]]} table per key. Only a SHA-256 of
 * each key is stored: keys are long random strings, so a slow password hash would add nothing.
 * The user's {@code id} is the stable identity; rotating a key replaces only its hash.
 *
 * <p>Changes are made on the parsed document and written back with tomlj, so comments and
 * layout in a hand-edited file survive. A hand edit is picked up within a second.
 */
public final class KeyStore {
    public static final String KEY_PREFIX = "jbk_";
    private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();
    private static final long RELOAD_CHECK_MILLIS = 1_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String HEADER = """
            # Jarband web keys: one [[user]] per key. The server re-reads this file within a second
            # of an edit. Keys themselves are never stored, only key_sha256.
            #   id        stable identity; marks and child keys refer to it
            #   parent    the key that created this one; a key never has more than its parent
            #   disabled  true locks out this key and every key below it
            #   channels  channel names, or ["*"] for all channels, including future ones;
            #             a granted channel can be listened to live
            #   history   recordings of the granted channels
            #   waterfall the live waterfall of the whole SDR span
            #   marks     marks on the granted channels
            #   delegate  may create keys with a subset of its own grants
            """;

    public record User(String id, String keySha256, String parentId, String label,
                       OffsetDateTime created, boolean disabled, Grants grants) {
    }

    private final Path file;
    private TomlParseResult document;
    private Map<String, User> byId = Map.of();
    private Map<String, User> byKeyHash = Map.of();
    private FileTime loadedModified;
    private long lastReloadCheckMillis;

    public KeyStore(Path file) throws IOException {
        this.file = file.toAbsolutePath().normalize();
        if (Files.exists(this.file)) {
            load();
        } else {
            document = Toml.parse(HEADER);
            index(List.of());
        }
    }

    public Path file() {
        return file;
    }

    /**
     * If the store has no keys, makes a root key with every grant and writes it to a file only
     * the owner can read. Returns that file, or {@code null} when keys already exist.
     */
    public synchronized Path bootstrapIfEmpty() throws IOException {
        if (!byId.isEmpty()) {
            return null;
        }
        String key = newKey();
        addUser(null, "root", Grants.ALL, key);
        Path keyFile = file.resolveSibling(file.getFileName() + ".root-key");
        Files.deleteIfExists(keyFile);
        createOwnerOnly(keyFile);
        Files.writeString(keyFile, key + "\n", StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
        return keyFile;
    }

    /** The key's principal, or {@code null} if the key is unknown or it or an ancestor is disabled. */
    public synchronized Principal authenticate(String key) {
        if (key == null || !key.startsWith(KEY_PREFIX)) {
            return null;
        }
        return authenticateHash(sha256(key));
    }

    /** Like {@link #authenticate}, for a connection that only kept the key's hash. */
    public synchronized Principal authenticateHash(String keySha256) {
        reloadIfChanged();
        User user = byKeyHash.get(keySha256);
        if (user == null) {
            // Perhaps a key added from the shell a moment ago. This costs only a stat unless
            // the file changed.
            reloadNow();
            user = byKeyHash.get(keySha256);
        }
        if (user == null) {
            return null;
        }
        Grants grants = effectiveGrants(user.id());
        return grants == null ? null : new Principal(user.id(), keySha256, grants);
    }

    /** The user's own grants narrowed by every ancestor's, or {@code null} if any of them is disabled. */
    public synchronized Grants effectiveGrants(String userId) {
        Grants grants = Grants.ALL;
        Set<String> seen = new HashSet<>();
        for (String id = userId; id != null; ) {
            User user = byId.get(id);
            if (user == null || user.disabled() || !seen.add(id)) {
                return null;
            }
            grants = grants.intersect(user.grants());
            id = user.parentId();
        }
        return grants;
    }

    public synchronized User user(String id) {
        return byId.get(id);
    }

    public synchronized List<User> users() {
        return List.copyOf(byId.values());
    }

    /** A new user's id and its key, which is never stored and so is only known this once. */
    public record Created(String id, String key) {
    }

    /** Adds a key under {@code parentId}, or a new root when null. */
    public synchronized Created create(String parentId, String label, Grants grants) throws IOException {
        reloadNow();
        if (parentId != null && !byId.containsKey(parentId)) {
            throw new IllegalArgumentException("No user " + parentId);
        }
        String key = newKey();
        return new Created(addUser(parentId, label, grants, key), key);
    }

    /** Gives the user a new key and returns it. The old key stops working at once. */
    public synchronized String rotate(String id) throws IOException {
        reloadNow();
        MutableTomlTable table = table(id);
        String key = newKey();
        table.set("key_sha256", sha256(key));
        save();
        return key;
    }

    /** Replaces the user's label, disabled flag and grants; a null argument leaves that part as is. */
    public synchronized void update(String id, String label, Boolean disabled, Grants grants) throws IOException {
        reloadNow();
        MutableTomlTable table = table(id);
        if (label != null) {
            table.set("label", label);
        }
        if (disabled != null) {
            table.set("disabled", disabled);
        }
        if (grants != null) {
            writeGrants(table, grants);
        }
        save();
    }

    /** Whether {@code id} is below {@code ancestorId} in the tree, not counting itself. */
    public synchronized boolean isBelow(String id, String ancestorId) {
        Set<String> seen = new HashSet<>();
        User user = byId.get(id);
        while (user != null && user.parentId() != null && seen.add(user.id())) {
            if (user.parentId().equals(ancestorId)) {
                return true;
            }
            user = byId.get(user.parentId());
        }
        return false;
    }

    private MutableTomlTable table(String id) {
        if (!byId.containsKey(id)) {
            throw new IllegalArgumentException("No user " + id);
        }
        MutableTomlArray array = (MutableTomlArray) document.getArray("user");
        for (int i = 0; i < array.size(); i++) {
            MutableTomlTable table = array.getTable(i);
            if (id.equals(table.getString("id"))) {
                return table;
            }
        }
        throw new IllegalStateException("User " + id + " is indexed but not in the document");
    }

    /** Picks up a hand edit before changing the file, so the change does not undo it. */
    private void reloadNow() {
        lastReloadCheckMillis = 0;
        reloadIfChanged();
    }

    private String addUser(String parentId, String label, Grants grants, String key) throws IOException {
        String id;
        do {
            id = "u_" + randomBase32(5);
        } while (byId.containsKey(id));
        MutableTomlTable table = MutableTomlTable.create();
        table.set("id", id);
        table.set("key_sha256", sha256(key));
        if (parentId != null) {
            table.set("parent", parentId);
        }
        table.set("label", label == null ? "" : label);
        table.set("created", OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS));
        table.set("disabled", false);
        writeGrants(table, grants);
        document.getOrCreateArray("user").add(table);
        save();
        return id;
    }

    private static void writeGrants(MutableTomlTable table, Grants grants) {
        table.set("channels", MutableTomlArray.copyOf(grants.channelList()));
        table.set("history", grants.history());
        table.set("waterfall", grants.waterfall());
        table.set("marks", grants.marks());
        table.set("delegate", grants.delegate());
    }

    private void load() throws IOException {
        TomlParseResult parsed = Toml.parse(file);
        if (parsed.hasErrors()) {
            throw new IOException("Invalid TOML in " + file + ": " + parsed.errors());
        }
        index(parseUsers(parsed));
        document = parsed;
        loadedModified = Files.getLastModifiedTime(file);
    }

    private void reloadIfChanged() {
        long now = System.currentTimeMillis();
        if (now - lastReloadCheckMillis < RELOAD_CHECK_MILLIS) {
            return;
        }
        lastReloadCheckMillis = now;
        try {
            if (Files.exists(file) && !Files.getLastModifiedTime(file).equals(loadedModified)) {
                load();
                System.out.println("Airband web: reloaded keys from " + file);
            }
        } catch (IOException | IllegalArgumentException e) {
            // Keep the keys already loaded rather than locking everyone out over a bad edit.
            System.err.println("Airband web: kept the previous keys, failed to reload " + file + ": "
                    + e.getMessage());
            try {
                loadedModified = Files.getLastModifiedTime(file);
            } catch (IOException ignored) {
                // Retried on the next check.
            }
        }
    }

    private static List<User> parseUsers(TomlTable toml) {
        TomlArray array = toml.getArray("user");
        var users = new ArrayList<User>();
        if (array == null) {
            return users;
        }
        for (int i = 0; i < array.size(); i++) {
            if (!(array.get(i) instanceof TomlTable table)) {
                throw new IllegalArgumentException("user entries must be tables");
            }
            String id = requireString(table, "id", i);
            String hash = requireString(table, "key_sha256", i).toLowerCase(java.util.Locale.ROOT);
            if (!hash.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("user " + id + ": key_sha256 is not a SHA-256 hex digest");
            }
            users.add(new User(id, hash, table.getString("parent"), table.getString("label", () -> ""),
                    table.getOffsetDateTime("created"), table.getBoolean("disabled", () -> false),
                    readGrants(table, id)));
        }
        return users;
    }

    private static Grants readGrants(TomlTable table, String id) {
        TomlArray array = table.getArray("channels");
        Set<String> channels = new HashSet<>();
        boolean all = false;
        if (array != null) {
            for (int i = 0; i < array.size(); i++) {
                if (!(array.get(i) instanceof String name)) {
                    throw new IllegalArgumentException("user " + id + ": channels must be strings");
                }
                if (name.equals("*")) {
                    all = true;
                } else {
                    channels.add(name);
                }
            }
        }
        return new Grants(all ? null : channels,
                table.getBoolean("history", () -> false),
                table.getBoolean("waterfall", () -> false),
                table.getBoolean("marks", () -> false),
                table.getBoolean("delegate", () -> false));
    }

    private static String requireString(TomlTable table, String key, int index) {
        String value = table.getString(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("user #" + (index + 1) + " has no " + key);
        }
        return value;
    }

    private void index(List<User> users) {
        var ids = new LinkedHashMap<String, User>();
        var hashes = new HashMap<String, User>();
        for (User user : users) {
            if (ids.putIfAbsent(user.id(), user) != null) {
                throw new IllegalArgumentException("Duplicate user id " + user.id());
            }
            if (hashes.putIfAbsent(user.keySha256(), user) != null) {
                throw new IllegalArgumentException("Users share a key: " + user.id());
            }
        }
        for (User user : users) {
            if (user.parentId() != null && !ids.containsKey(user.parentId())) {
                throw new IllegalArgumentException("user " + user.id() + " has an unknown parent " + user.parentId());
            }
        }
        byId = ids;
        byKeyHash = hashes;
    }

    private void save() throws IOException {
        String text = document.toToml();
        TomlParseResult check = Toml.parse(text);
        if (check.hasErrors()) {
            throw new IOException("Refusing to write keys that do not parse back: " + check.errors());
        }
        List<User> users = parseUsers(check);
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(temp);
        createOwnerOnly(temp);
        Files.writeString(temp, text, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        index(users);
        loadedModified = Files.getLastModifiedTime(file);
    }

    private static void createOwnerOnly(Path path) throws IOException {
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            Files.createFile(path);
        } catch (FileAlreadyExistsException e) {
            throw new IOException("Unexpected existing file " + path, e);
        }
    }

    static String newKey() {
        return KEY_PREFIX + randomBase32(20);
    }

    static String sha256(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String randomBase32(int bytes) {
        byte[] random = new byte[bytes];
        RANDOM.nextBytes(random);
        StringBuilder out = new StringBuilder((bytes * 8 + 4) / 5);
        int buffer = 0;
        int bits = 0;
        for (byte b : random) {
            buffer = (buffer << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                out.append(BASE32[(buffer >>> (bits - 5)) & 31]);
                bits -= 5;
            }
        }
        if (bits > 0) {
            out.append(BASE32[(buffer << (5 - bits)) & 31]);
        }
        return out.toString();
    }
}
