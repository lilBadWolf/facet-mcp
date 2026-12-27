package facet.mcp.hub;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A copy of everything kept (the database and the notes) once a day, as facet-<date>.zip in
 * mcp.backup.dir, owner-only: it holds what the database does, people's pictures and the Home
 * Assistant token among it. The newest mcp.backup.keep of them stay; 0 turns the daily one off. To go back to one: stop
 * the server, remove facet.db, facet.db-wal and facet.db-shm, unzip it into the data folder, start.
 */
@Component
public class Backup {

    private static final Logger log = LoggerFactory.getLogger(Backup.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss");
    private static final String NAME = "facet-\\d{4}-\\d{2}-\\d{2}-\\d{6}\\.zip";
    static final Duration EVERY = Duration.ofHours(24);

    private final Path data, dir;
    private final int keep;
    private ScheduledExecutorService timer;
    private volatile String error;                 // why the last try failed; null: it didn't

    public Backup(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir,
                  @Value("${mcp.backup.dir:}") String dir, @Value("${mcp.backup.keep:7}") int keep) {
        this.data = Path.of(dataDir);
        this.dir = dir == null || dir.isBlank() ? data.resolve("backups") : Path.of(dir.strip());
        this.keep = Math.max(0, keep);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (keep == 0) return;
        timer = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "backup"); t.setDaemon(true); return t; });
        timer.scheduleWithFixedDelay(this::whenDue, 2, 60, TimeUnit.MINUTES);
    }

    @PreDestroy
    void stop() { if (timer != null) timer.shutdownNow(); }

    void whenDue() {
        List<Path> have = files();
        if (have.isEmpty() || System.currentTimeMillis() - at(have.get(0)) >= EVERY.toMillis()) now();
    }

    /** Makes one now: what to say about it, and whether it worked. */
    public synchronized Map<String, Object> now() {
        Path db = null, part = null;
        try {
            Files.createDirectories(dir);
            if (!dir.equals(data)) ownerOnly(dir, "rwx------");
            db = Files.createTempFile(dir, "facet-", ".db.part");
            part = Files.createTempFile(dir, "facet-", ".zip.part");      // both owner-only from the start
            Files.delete(db);                                             // VACUUM INTO makes it (its folder is owner-only)
            Db live = Db.at(data);
            synchronized (live) {
                try (PreparedStatement p = live.conn().prepareStatement("VACUUM INTO ?")) { p.setString(1, db.toString()); p.execute(); }
            }
            ownerOnly(db, "rw-------");
            try (OutputStream out = Files.newOutputStream(part); ZipOutputStream zip = new ZipOutputStream(out)) {
                add(zip, "facet.db", db);
                Path notes = data.resolve("notes");
                if (Files.isDirectory(notes)) {
                    List<Path> all;
                    try (Stream<Path> s = Files.list(notes)) { all = s.filter(Files::isRegularFile).sorted().toList(); }
                    for (Path n : all) add(zip, "notes/" + n.getFileName(), n);
                }
            }
            Path done = dir.resolve("facet-" + LocalDateTime.now().format(STAMP) + ".zip");
            Files.move(part, done, StandardCopyOption.REPLACE_EXISTING);
            for (Path old : files().stream().skip(Math.max(1, keep)).toList()) Files.deleteIfExists(old);
            error = null;
            log.info("Backed up to {}", done);
            return Map.of("ok", true, "said", "Backed up.");
        } catch (IOException | SQLException e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("Couldn't back up to {}: {}", dir, error);
            return Map.of("ok", false, "said", "Couldn't back up: " + error);
        } finally {
            for (Path p : new Path[]{db, part}) if (p != null) try { Files.deleteIfExists(p); } catch (IOException ignored) { }
        }
    }

    private static void add(ZipOutputStream zip, String name, Path file) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        Files.copy(file, zip);
        zip.closeEntry();
    }

    private static void ownerOnly(Path p, String mode) throws IOException {
        try { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode)); }
        catch (UnsupportedOperationException ignored) { /* not a POSIX file system */ }
    }

    /** The backups there, newest first. */
    List<Path> files() {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().matches(NAME)).sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed()).toList();
        } catch (IOException e) { return List.of(); }
    }

    private static long at(Path p) {
        try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0; }
    }

    /** For the dashboard: daily, last (epoch ms or null), count, bytes (the last one's), keep, dir, error. */
    public Map<String, Object> status() {
        List<Path> have = files();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("daily", keep > 0);
        m.put("last", have.isEmpty() ? null : at(have.get(0)));
        m.put("count", have.size());
        try { m.put("bytes", have.isEmpty() ? 0 : Files.size(have.get(0))); } catch (IOException e) { m.put("bytes", 0); }
        m.put("keep", keep);
        m.put("dir", dir.toString());
        m.put("error", error);
        return m;
    }
}
