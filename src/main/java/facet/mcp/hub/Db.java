package facet.mcp.hub;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The tool server's database: one SQLite file, facet.db, in the data folder (owner-only: it holds
 * the Home Assistant token). Tables for what grows (memories and their vectors, the face catalog's
 * people, reference pictures and their fingerprints) and a docs table for the small lists
 * (reminders, held messages, cameras, integrations: one JSON document each, see JsonFile).
 *
 * One per data folder (Db.at), one connection, its calls serialized: SQLite has one writer at a
 * time anyway, and these are small, quick statements. WAL, so a reader never waits on a writer.
 *
 * Moving in: each JSON file the server used to keep is read once, the first time its data is
 * asked for, then renamed *.migrated (kept as a backup).
 */
public final class Db {

    private static final Logger log = LoggerFactory.getLogger(Db.class);
    private static final Map<Path, Db> OPEN = new ConcurrentHashMap<>();

    private final Path dir;
    private final Connection conn;

    /** The database in this data folder, opened (and made) once. */
    public static Db at(Path dataDir) {
        return OPEN.computeIfAbsent(dataDir.toAbsolutePath().normalize(), Db::new);
    }

    public static Db at(String dataDir) { return at(Path.of(dataDir)); }

    private Db(Path dir) {
        this.dir = dir;
        try {
            Files.createDirectories(dir);
            Path file = dir.resolve("facet.db");
            boolean fresh = !Files.exists(file);
            conn = DriverManager.getConnection("jdbc:sqlite:" + file);
            if (fresh) {
                try { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")); }
                catch (UnsupportedOperationException ignored) { /* not a POSIX file system */ }
            }
            try (Statement s = conn.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("PRAGMA synchronous=NORMAL");
                s.execute("PRAGMA foreign_keys=ON");
                s.execute("CREATE TABLE IF NOT EXISTS docs (name TEXT PRIMARY KEY, json TEXT NOT NULL)");
                s.execute("CREATE TABLE IF NOT EXISTS memories (id INTEGER PRIMARY KEY, text TEXT NOT NULL, persona TEXT, "
                        + "created TEXT, about TEXT, kind TEXT, place TEXT)");
                addColumns(s, "memories", "kind", "place");
                s.execute("CREATE INDEX IF NOT EXISTS memories_about ON memories (about COLLATE NOCASE)");
                s.execute("CREATE TABLE IF NOT EXISTS memory_vectors (id INTEGER PRIMARY KEY, text TEXT NOT NULL, v BLOB NOT NULL)");
                s.execute("CREATE TABLE IF NOT EXISTS people (id INTEGER PRIMARY KEY, name TEXT, first INTEGER, last INTEGER, seen INTEGER)");
                s.execute("CREATE TABLE IF NOT EXISTS shots (id INTEGER PRIMARY KEY, person INTEGER NOT NULL, file INTEGER NOT NULL, "
                        + "at INTEGER, px INTEGER, src TEXT, v BLOB NOT NULL)");
                s.execute("CREATE INDEX IF NOT EXISTS shots_person ON shots (person)");
                s.execute("CREATE TABLE IF NOT EXISTS face_images (person INTEGER NOT NULL, file INTEGER NOT NULL, jpeg BLOB NOT NULL, "
                        + "PRIMARY KEY (person, file))");
                s.execute("CREATE TABLE IF NOT EXISTS not_faces (id INTEGER PRIMARY KEY, at INTEGER, src TEXT, v BLOB NOT NULL, jpeg BLOB)");
                s.execute("CREATE TABLE IF NOT EXISTS room_cams (camera TEXT PRIMARY KEY COLLATE NOCASE, room TEXT, at INTEGER NOT NULL DEFAULT 0, "
                        + "summary TEXT, epoch INTEGER NOT NULL DEFAULT 0, note TEXT)");
                s.execute("CREATE TABLE IF NOT EXISTS room_things (id INTEGER PRIMARY KEY, camera TEXT NOT NULL COLLATE NOCASE, names TEXT NOT NULL, "
                        + "place TEXT, look TEXT, box TEXT NOT NULL, first INTEGER NOT NULL, last INTEGER NOT NULL, seen INTEGER NOT NULL, epoch INTEGER NOT NULL)");
                s.execute("CREATE INDEX IF NOT EXISTS room_things_camera ON room_things (camera)");
                s.execute("CREATE TABLE IF NOT EXISTS moved_in (name TEXT PRIMARY KEY)");
            }
            if (fresh) log.info("Made the database {}", file);
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Can't open the database in " + dir + ": " + e.getMessage(), e);
        }
    }

    /** Text columns a table made by an older version doesn't have yet. */
    private static void addColumns(Statement s, String table, String... columns) throws SQLException {
        java.util.Set<String> has = new java.util.HashSet<>();
        try (ResultSet r = s.executeQuery("PRAGMA table_info(" + table + ")")) { while (r.next()) has.add(r.getString("name")); }
        for (String c : columns) if (!has.contains(c)) s.execute("ALTER TABLE " + table + " ADD COLUMN " + c + " TEXT");
    }

    public Path dir() { return dir; }

    /** The connection, for a caller's own statements: hold this Db's lock (synchronized (db)) while using it. */
    public Connection conn() { return conn; }

    // ---- docs: one JSON document per name ------------------------------------------------------

    public synchronized String doc(String name) {
        try (PreparedStatement p = conn.prepareStatement("SELECT json FROM docs WHERE name = ?")) {
            p.setString(1, name);
            try (ResultSet r = p.executeQuery()) { return r.next() ? r.getString(1) : null; }
        } catch (SQLException e) {
            throw new IllegalStateException("Can't read " + name + " from the database: " + e.getMessage(), e);
        }
    }

    public synchronized void putDoc(String name, String json) {
        try (PreparedStatement p = conn.prepareStatement("INSERT INTO docs (name, json) VALUES (?, ?) "
                + "ON CONFLICT (name) DO UPDATE SET json = excluded.json")) {
            p.setString(1, name);
            p.setString(2, json);
            p.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Can't save " + name + " to the database: " + e.getMessage(), e);
        }
    }

    // ---- moving in from the old JSON files ----------------------------------------------------------

    /** Whether this old file's data was moved in already (marked once done). */
    public synchronized boolean movedIn(String name) {
        try (PreparedStatement p = conn.prepareStatement("SELECT 1 FROM moved_in WHERE name = ?")) {
            p.setString(1, name);
            try (ResultSet r = p.executeQuery()) { return r.next(); }
        } catch (SQLException e) {
            return false;
        }
    }

    /** Marks an old file moved in, and renames it *.migrated (a backup). */
    public synchronized void markMovedIn(String name, Path file) {
        try (PreparedStatement p = conn.prepareStatement("INSERT OR IGNORE INTO moved_in (name) VALUES (?)")) {
            p.setString(1, name);
            p.executeUpdate();
        } catch (SQLException e) {
            log.warn("Couldn't mark {} moved in: {}", name, e.getMessage());
        }
        if (file != null && Files.exists(file)) {
            try {
                Files.move(file, file.resolveSibling(file.getFileName() + ".migrated"), StandardCopyOption.REPLACE_EXISTING);
                log.info("Moved {} into the database (the file is kept as {}.migrated)", file.getFileName(), file.getFileName());
            } catch (IOException e) {
                log.warn("Moved {} in, but couldn't rename it: {}", file, e.getMessage());
            }
        }
    }

    // ---- vectors as BLOBs ----------------------------------------------------------------------------

    public static byte[] blob(float[] v) {
        ByteBuffer b = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float x : v) b.putFloat(x);
        return b.array();
    }

    public static float[] floats(byte[] blob) {
        ByteBuffer b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        float[] v = new float[blob.length / 4];
        for (int i = 0; i < v.length; i++) v[i] = b.getFloat();
        return v;
    }
}
