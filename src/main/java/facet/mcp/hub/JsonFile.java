package facet.mcp.hub;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A list of records, kept as one JSON document in the data folder's database (Db, the docs table)
 * under the file name it used to have ("reminders.json"). The old file, if there is one, is moved
 * in the first time the list is read, and kept as *.migrated.
 */
public final class JsonFile {

    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private JsonFile() {}

    public static <T> List<T> read(Path file, Class<T> type) {
        try {
            String text = text(file);
            if (text == null) return new ArrayList<>();
            return new ArrayList<>(JSON.readValue(text, JSON.getTypeFactory().constructCollectionType(List.class, type)));
        } catch (IOException e) {
            throw new UncheckedIOException("Can't read " + file.getFileName() + ": " + e.getMessage(), e);
        }
    }

    public static void write(Path file, Object value) {
        try {
            Db db = Db.at(file.toAbsolutePath().getParent());
            String name = file.getFileName().toString();
            db.putDoc(name, JSON.writeValueAsString(value));
            if (!db.movedIn(name)) db.markMovedIn(name, file);
        } catch (IOException e) {
            throw new UncheckedIOException("Can't write " + file.getFileName() + ": " + e.getMessage(), e);
        }
    }

    /** The document's JSON (moving the old file in first, once), or null when there's none. */
    public static String text(Path file) throws IOException {
        Db db = Db.at(file.toAbsolutePath().getParent());
        String name = file.getFileName().toString();
        if (!db.movedIn(name)) {
            if (Files.exists(file) && db.doc(name) == null) db.putDoc(name, Files.readString(file));
            db.markMovedIn(name, file);
        }
        return db.doc(name);
    }

    /** Saves a document's JSON as is. */
    public static void writeText(Path file, String json) {
        Db db = Db.at(file.toAbsolutePath().getParent());
        String name = file.getFileName().toString();
        db.putDoc(name, json);
        if (!db.movedIn(name)) db.markMovedIn(name, file);
    }
}
