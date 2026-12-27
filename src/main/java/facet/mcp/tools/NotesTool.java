package facet.mcp.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Notes the bots keep for the user, one Markdown file per note in the server's data folder
 * (notes/&lt;title&gt;.md, first line "# Title"), so they're readable and editable by hand too.
 */
@Service
public class NotesTool {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE MMM d", Locale.US);

    private final Path dir;

    public NotesTool(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir) {
        this.dir = Path.of(dataDir, "notes");
    }

    record Note(String title, String body, Path file, Instant modified) {}

    @Tool(name = "note_save", description = "Save a note for the user, or add to an existing note with the same "
            + "title (e.g. 'gift ideas', 'packing list', 'car maintenance'). Use for anything longer than a single "
            + "fact: lists, ideas, instructions. Notes can be read, searched and listed later.")
    public synchronized String save(
            @ToolParam(description = "The text to save") String text,
            @ToolParam(description = "The note's title; omit to name it after the first words", required = false) String title,
            @ToolParam(description = "'append' (default) adds to an existing note; 'replace' overwrites it",
                    required = false) String mode) {
        if (text == null || text.isBlank()) return "Error: text is required";
        String t = title == null || title.isBlank() ? firstWords(text, 6) : title.strip();
        Note existing = find(t);
        boolean replace = mode != null && mode.strip().equalsIgnoreCase("replace");
        if (existing != null && !replace) {
            String body = existing.body().isBlank() ? text.strip() : existing.body().stripTrailing() + "\n" + text.strip();
            write(existing.file(), existing.title(), body);
            return "Added to the note '" + existing.title() + "'.";
        }
        Path f = existing != null ? existing.file() : dir.resolve(slug(t) + ".md");
        write(f, existing != null ? existing.title() : t, text.strip());
        return (existing != null ? "Replaced" : "Saved") + " the note '" + (existing != null ? existing.title() : t) + "'.";
    }

    @Tool(name = "note_read", description = "Read a saved note by its title (close matches work).")
    public synchronized String read(@ToolParam(description = "The note's title") String title) {
        Note n = find(title);
        if (n == null) return "There's no note called '" + title + "'." + suggestions();
        return n.title() + " (updated " + when(n.modified()) + ")\n\n" + n.body();
    }

    @Tool(name = "note_search", description = "Search the user's saved notes for words, and return the matching "
            + "notes with the lines that match.")
    public synchronized String search(@ToolParam(description = "Words to look for") String query) {
        Set<String> q = Words.stems(query);
        if (q.isEmpty()) return "Error: give some words to search for";
        List<Note> notes = all();
        record Hit(Note note, int score) {}
        List<Hit> hits = new ArrayList<>();
        for (Note n : notes) {
            int s = Words.score(q, n.title()) * 2 + Words.score(q, n.body());
            if (s > 0) hits.add(new Hit(n, s));
        }
        if (hits.isEmpty()) return "No notes match '" + query.strip() + "'.";
        hits.sort(Comparator.comparingInt((Hit h) -> -h.score()));
        StringBuilder sb = new StringBuilder();
        for (Hit h : hits.subList(0, Math.min(8, hits.size()))) {
            sb.append("- ").append(h.note().title()).append("\n");
            int shown = 0;
            for (String line : h.note().body().split("\\R")) {
                if (shown < 3 && !line.isBlank() && Words.score(q, line) > 0) {
                    sb.append("    ").append(line.strip()).append("\n");
                    shown++;
                }
            }
        }
        return sb.toString().strip();
    }

    @Tool(name = "note_list", description = "List the user's saved notes, newest first.")
    public synchronized String list() {
        List<Note> notes = all();
        if (notes.isEmpty()) return "There are no notes yet.";
        StringBuilder sb = new StringBuilder();
        for (Note n : notes) sb.append("- ").append(n.title()).append(" (").append(when(n.modified())).append(")\n");
        return sb.toString().strip();
    }

    @Tool(name = "note_delete", description = "Delete a saved note by its title. Only when the user asks.")
    public synchronized String delete(@ToolParam(description = "The note's title") String title) {
        Note n = find(title);
        if (n == null) return "There's no note called '" + title + "'." + suggestions();
        try {
            Files.delete(n.file());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return "Deleted the note '" + n.title() + "'.";
    }

    // ---- storage ---------------------------------------------------------------------------

    public synchronized int count() { return all().size(); }

    List<Note> all() {
        if (!Files.isDirectory(dir)) return new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.toString().endsWith(".md")).map(this::load)
                    .sorted(Comparator.comparing(Note::modified).reversed()).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Note load(Path f) {
        try {
            String text = Files.readString(f);
            String title = f.getFileName().toString().replaceFirst("\\.md$", "");
            String body = text;
            if (text.startsWith("# ")) {
                int nl = text.indexOf('\n');
                title = (nl < 0 ? text.substring(2) : text.substring(2, nl)).strip();
                body = nl < 0 ? "" : text.substring(nl + 1).strip();
            }
            return new Note(title, body, f, Files.getLastModifiedTime(f).toInstant());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Exact title, then same slug, then a title containing the words. */
    Note find(String title) {
        if (title == null || title.isBlank()) return null;
        String t = title.strip();
        List<Note> notes = all();
        for (Note n : notes) if (n.title().equalsIgnoreCase(t)) return n;
        String s = slug(t);
        for (Note n : notes) if (slug(n.title()).equals(s)) return n;
        for (Note n : notes) if (slug(n.title()).contains(s) || s.contains(slug(n.title()))) return n;
        return null;
    }

    private void write(Path f, String title, String body) {
        try {
            Files.createDirectories(dir);
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.writeString(tmp, "# " + title + "\n\n" + body.strip() + "\n");
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String suggestions() {
        List<Note> notes = all();
        if (notes.isEmpty()) return " There are no notes yet.";
        return " Notes: " + String.join(", ", notes.stream().limit(10).map(Note::title).toList()) + ".";
    }

    static String slug(String s) {
        String out = s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "");
        if (out.length() > 60) out = out.substring(0, 60).replaceAll("-+$", "");
        return out.isEmpty() ? "note" : out;
    }

    static String firstWords(String text, int n) {
        String[] w = text.strip().split("\\s+");
        String t = String.join(" ", Arrays.copyOf(w, Math.min(n, w.length))).replaceAll("[.,;:!?]+$", "");
        return t.isEmpty() ? "Note" : Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }

    private static String when(Instant t) {
        return DAY.format(t.atZone(ZoneId.systemDefault()));
    }
}
