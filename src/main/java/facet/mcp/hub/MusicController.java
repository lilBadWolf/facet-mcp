package facet.mcp.hub;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The music a Facet can play (its play_music): GET /music/songs lists it, [{id, artist, title, folder}],
 * and GET /music/file/{id} is one song. Off until mcp.music.dir names a folder; mcp.music.folders
 * narrows it to some of the folders in there. Copies of the other server's songs (MusicCopy) are listed
 * too, after its own. Only files found by the scan are ever served, by id.
 * Artist and title come from an MP3's ID3 tag, else from a file name like "Artist - Title.mp3".
 */
@RestController
public class MusicController {

    static final long MAX_BYTES = 60L * 1024 * 1024;       // hour-long mixes are left out: a face loads a whole song
    static final long RESCAN_MS = 30_000;
    private static final Map<String, String> TYPES = Map.of("mp3", "audio/mpeg", "m4a", "audio/mp4",
            "flac", "audio/flac", "ogg", "audio/ogg", "opus", "audio/ogg");

    record Song(String id, String artist, String title, String folder) {}
    private record Entry(Song song, Path file, long size, long modified, boolean own) {}

    private final Path dir, copies;                       // each null: none
    private final List<String> folders;
    private Map<String, Entry> songs = Map.of();           // by id
    private long scanned;
    private boolean whole;                                 // the last look could read all of its own folders

    public MusicController(String dir, String folders) { this(dir, folders, null); }

    @org.springframework.beans.factory.annotation.Autowired
    public MusicController(@Value("${mcp.music.dir:}") String dir, @Value("${mcp.music.folders:}") String folders,
                           @Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir) {
        this.copies = dataDir == null ? null : Path.of(dataDir, "music-copy").toAbsolutePath().normalize();
        this.dir = dir == null || dir.isBlank() ? null : Path.of(dir.strip()).toAbsolutePath().normalize();
        this.folders = Arrays.stream((folders == null ? "" : folders).split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /** A music folder is set, or there are copies to play. */
    boolean on() { return dir != null || !index().isEmpty(); }

    int count() { return index().size(); }

    Path copies() { return copies; }

    synchronized void rescan() { scanned = 0; }

    synchronized java.util.Set<String> ownIds() {
        java.util.Set<String> ids = new java.util.HashSet<>();
        index().forEach((id, e) -> { if (e.own()) ids.add(id); });
        return ids;
    }

    /** Its own songs for a peer to copy, without the copies: null when a folder of them can't be read now. */
    synchronized List<Map<String, Object>> own() {
        rescan();
        List<Map<String, Object>> out = new ArrayList<>();
        index().forEach((id, e) -> {
            if (e.own()) out.add(Map.of("id", id, "path", dir.relativize(e.file()).toString().replace('\\', '/'), "size", e.size(), "modified", e.modified()));
        });
        return whole ? out : null;
    }

    boolean hasOwn() { return dir != null; }

    static boolean plays(Path p) { return TYPES.containsKey(extension(p)); }

    @GetMapping("/music/songs")
    public ResponseEntity<Object> list() {
        if (!on()) return ResponseEntity.status(404).body(Map.of("said", "No music folder is set up."));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(index().values().stream().map(Entry::song).toList());
    }

    @GetMapping("/music/file/{id}")
    public ResponseEntity<Resource> file(@PathVariable String id) {
        Entry e = index().get(id);
        if (e == null || !Files.isRegularFile(e.file())) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(TYPES.get(extension(e.file()))))
                .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate())
                .header(HttpHeaders.ACCEPT_RANGES, "bytes").body(new FileSystemResource(e.file()));
    }

    /** The songs there now, looked for again when the last look is old; files that haven't changed keep their entry. */
    synchronized Map<String, Entry> index() {
        long now = System.currentTimeMillis();
        if (scanned != 0 && now - scanned < RESCAN_MS) return songs;
        Map<String, Entry> found = new LinkedHashMap<>();
        whole = true;
        if (dir != null) look(dir, folders.isEmpty() ? List.of(dir) : folders.stream().map(f -> dir.resolve(f).normalize()).filter(p -> p.startsWith(dir)).toList(), true, found);
        if (copies != null && Files.isDirectory(copies)) look(copies, List.of(copies), false, found);
        songs = found;
        scanned = System.currentTimeMillis();
        return songs;
    }

    private void look(Path base, List<Path> roots, boolean own, Map<String, Entry> found) {
        for (Path root : roots) {
            if (!Files.isDirectory(root)) { if (own) whole = false; continue; }
            List<Path> files;
            try (Stream<Path> walk = Files.walk(root, own ? 6 : 8)) {     // links aren't followed: nothing outside the folder
                files = walk.filter(p -> TYPES.containsKey(extension(p)) && Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        .sorted(Comparator.comparing(Path::toString)).toList();
            } catch (IOException | java.io.UncheckedIOException e) { if (own) whole = false; continue; }
            for (Path p : files) {
                try {
                    long size = Files.size(p), modified = Files.getLastModifiedTime(p).toMillis();
                    if (size == 0 || size > MAX_BYTES) continue;
                    String id = id(base.relativize(p).toString());
                    if (found.containsKey(id)) continue;                  // its own, before a copy of it
                    Entry had = songs.get(id);
                    found.put(id, had != null && had.file().equals(p) && had.size() == size && had.modified() == modified ? had
                            : new Entry(read(base, p, id), p, size, modified, own));
                } catch (IOException e) { if (own) whole = false; /* gone or unreadable: not listed */ }
            }
        }
    }

    private Song read(Path base, Path p, String id) throws IOException {
        String[] tag = extension(p).equals("mp3") ? id3(p) : new String[2];
        String[] name = fromName(p.getFileName().toString());
        Path in = base.relativize(p).getParent();
        boolean tagged = tag[1] != null;
        return new Song(id, tag[0] != null ? tag[0] : tagged ? "" : name[0], tagged ? tag[1] : name[1], in == null ? "" : in.toString().replace('\\', '/'));
    }

    static String extension(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot < 1 ? "" : n.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static String id(String path) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(path.replace('\\', '/').getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** {artist, title} from "Artist - Title (Official Audio).mp3"; no " - ", no artist (""). */
    static String[] fromName(String file) {
        int dot = file.lastIndexOf('.');
        String n = (dot > 0 ? file.substring(0, dot) : file).replaceAll("(?i)\\s*[(\\[][^)\\]]*\\b(official|audio|video|lyrics?|remaster(ed)?|hd|hq)\\b[^)\\]]*[)\\]]", "").strip();
        int dash = n.indexOf(" - ");
        return dash < 1 ? new String[] {"", n} : new String[] {n.substring(0, dash).strip(), n.substring(dash + 3).strip()};
    }

    /** {artist, title} from an MP3's ID3v2.3 or 2.4 tag; null for each it doesn't have. */
    static String[] id3(Path file) throws IOException {
        String[] out = new String[2];
        try (InputStream in = Files.newInputStream(file)) {
            byte[] h = in.readNBytes(10);
            if (h.length < 10 || h[0] != 'I' || h[1] != 'D' || h[2] != '3' || (h[3] != 3 && h[3] != 4)) return out;
            boolean v4 = h[3] == 4;
            byte[] b = in.readNBytes(Math.min(size(h, 6, true), 1 << 20));    // text comes before any big picture
            int at = 0;
            if ((h[5] & 0x40) != 0 && b.length >= 4) at = v4 ? size(b, 0, true) : size(b, 0, false) + 4;
            while (at >= 0 && at + 10 <= b.length && b[at] != 0) {
                String frame = new String(b, at, 4, StandardCharsets.ISO_8859_1);
                int n = size(b, at + 4, v4);
                if (n < 0 || n > b.length - at - 10) break;
                if (n > 1 && frame.equals("TPE1")) out[0] = text(b, at + 10, n);
                if (n > 1 && frame.equals("TIT2")) out[1] = text(b, at + 10, n);
                at += 10 + n;
            }
        }
        return out;
    }

    private static int size(byte[] b, int at, boolean seven) {
        int s = seven ? 7 : 8, m = seven ? 0x7f : 0xff;
        return (b[at] & m) << 3 * s | (b[at + 1] & m) << 2 * s | (b[at + 2] & m) << s | (b[at + 3] & m);
    }

    private static String text(byte[] b, int at, int n) {
        Charset c = switch (b[at]) {
            case 1 -> StandardCharsets.UTF_16;
            case 2 -> StandardCharsets.UTF_16BE;
            case 3 -> StandardCharsets.UTF_8;
            default -> StandardCharsets.ISO_8859_1;
        };
        List<String> parts = new ArrayList<>();                 // several artists are separated by a zero
        for (String s : new String(b, at + 1, n - 1, c).split("\0")) if (!s.isBlank()) parts.add(s.replace("\uFEFF", "").strip());
        return parts.isEmpty() ? null : String.join(", ", parts);
    }
}
