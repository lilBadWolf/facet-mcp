package facet.mcp.hub;

import facet.mcp.tools.FaceIndex;
import facet.mcp.tools.MemoryTool;
import facet.mcp.tools.PeopleBoard;
import facet.mcp.tools.VoiceIndex;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * The face catalog over plain HTTP: POST /faces/identify (a JPEG: who's in it, for the app's
 * webcam look), POST /faces/peek (the same, keeping nothing), and for the People page: GET /faces, GET /faces/{id}.jpg (their best picture),
 * POST /faces/{id} {"name": "Sam"} (a name another entry has merges them), DELETE /faces/{id},
 * and each reference picture: GET /faces/{id}/{file}.jpg, DELETE /faces/{id}/{file},
 * POST /faces/{id}/{file}/move {"name": "Ana"} or {"to": 7}; and POST /faces/enroll?name= (a JPEG: a
 * reference picture added by hand, a new person when nobody has the name). What was never a face: POST
 * /faces/{id}/notface or /faces/{id}/{file}/notface, GET /faces/not and /faces/not/{n}.jpg, DELETE /faces/not/{n}.
 */
@RestController
public class FaceController {

    private final FaceIndex faces;
    private final PeopleBoard people;
    private final MemoryTool memory;
    private final VoiceIndex voices;

    public FaceController(FaceIndex faces, PeopleBoard people, MemoryTool memory, VoiceIndex voices) {
        this.faces = faces;
        this.people = people;
        this.memory = memory;
        this.voices = voices;
    }

    @PostMapping(value = "/faces/identify", consumes = {MediaType.IMAGE_JPEG_VALUE, MediaType.APPLICATION_OCTET_STREAM_VALUE})
    public Map<String, Object> identify(@RequestBody byte[] jpeg, @RequestParam(required = false) String client,
                                        @RequestParam(required = false) String room) {
        if (jpeg.length > 6 * 1024 * 1024 || !faces.ready()) return Map.of("text", "", "faces", List.of());
        List<FaceIndex.Seen> seen = faces.identify(jpeg, client == null ? "" : client);
        if (client != null) people.look(client, room, seen);
        return Map.of("text", FaceIndex.describe(seen) + FaceIndex.group(seen, 0), "faces", seen);
    }

    /** Who's in a picture, and nothing more: no face is kept, and it doesn't count as anybody being seen. */
    @PostMapping(value = "/faces/peek", consumes = {MediaType.IMAGE_JPEG_VALUE, MediaType.APPLICATION_OCTET_STREAM_VALUE})
    public Map<String, Object> peek(@RequestBody byte[] jpeg) {
        return Map.of("faces", jpeg.length > 6 * 1024 * 1024 || !faces.ready() ? List.of() : faces.peek(jpeg));
    }

    /**
     * A picture added by hand (the People page): POST /faces/enroll, a JPEG, and ?name= once asked.
     * Answers {said, name, added, ask}: ask = nobody matched, say who it is (send it again with name).
     */
    @PostMapping(value = "/faces/enroll", consumes = {MediaType.IMAGE_JPEG_VALUE, MediaType.APPLICATION_OCTET_STREAM_VALUE})
    public Object enroll(@RequestBody byte[] jpeg, @RequestParam(required = false) String name,
                         @RequestParam(required = false) String from) {
        if (jpeg.length > 6 * 1024 * 1024) return Map.of("said", "That picture is too big (6 MB at most).");
        return faces.enroll(jpeg, name, from == null || from.isBlank() ? "added by hand" : from);
    }

    @GetMapping("/faces")
    public Map<String, Object> catalog() {
        Map<String, Integer> counts = memory.counts();
        List<Map<String, Object>> list = faces.catalog();
        for (Map<String, Object> p : list)
            p.put("memories", p.get("name") instanceof String n ? counts.getOrDefault(n.toLowerCase(java.util.Locale.ROOT), 0) : 0);
        return Map.of("ready", faces.ready(), "people", list);
    }

    // ---- what the Facets remember about someone (MemoryTool, "about") ----------------------------

    /** GET /memories?about=Sam: their facts, newest first. */
    @GetMapping("/memories")
    public Map<String, Object> memories(@RequestParam String about) {
        return Map.of("memories", memory.about(about));
    }

    /** GET /memories/own: what each character remembers for itself, {"own": {"house": [...]}}. */
    @GetMapping("/memories/own")
    public Map<String, Object> ownMemories() {
        return Map.of("own", memory.own());
    }

    /** POST /diary {"persona", "text", "about", "place", "keep"}: a line in a character's own diary, from the Facet
     *  it was on. No admin key, like identify: every Facet writes here, and nothing is read back. */
    @PostMapping("/diary")
    public Map<String, Object> diary(@RequestBody Map<String, Object> body) {
        java.util.function.Function<String, String> str = k -> body.get(k) instanceof String s && s.length() <= 300 ? s : null;
        String said = memory.moment(str.apply("persona"), str.apply("text"), str.apply("about"), str.apply("place"),
                Boolean.TRUE.equals(body.get("keep")));
        return Map.of("ok", said.startsWith("Noted"), "said", said.startsWith("Already") ? "Already in the diary." : said);
    }

    /** POST /memories {"text": "Sam loves horses", "about": "Sam"}: a fact added by hand. With "persona" (and no
     *  "about" needed): a line in that character's own diary, "keep" unless false. */
    @PostMapping("/memories")
    public Map<String, Object> addMemory(@RequestBody Map<String, Object> body) {
        String text = body.get("text") instanceof String t ? t : "", about = body.get("about") instanceof String a ? a : "";
        if (body.get("persona") instanceof String p && !p.isBlank() && p.length() <= 100)
            return Map.of("said", memory.moment(p, text, about, null, !Boolean.FALSE.equals(body.get("keep"))));
        if (text.isBlank() || text.length() > 300 || about.isBlank()) return Map.of("said", "A fact (up to 300 characters) and who it's about are needed.");
        return Map.of("said", memory.remember(text, null, about));
    }

    /** POST /memories/{id} {"text", "keep", "was"}: other words, or whether a diary line stays (was: the words shown). */
    @PostMapping("/memories/{id}")
    public Map<String, Object> editMemory(@PathVariable int id, @RequestBody Map<String, Object> body) {
        String said = memory.edit(id, body.get("text") instanceof String t ? t : null, body.get("keep") instanceof Boolean k ? k : null,
                body.get("was") instanceof String w ? w : null);
        return Map.of("ok", !said.startsWith("Error"), "said", said.replaceFirst("^Error: ", ""));
    }

    /** DELETE /memories/{id}: forget one. */
    @DeleteMapping("/memories/{id}")
    public Map<String, Object> forgetMemory(@PathVariable int id) {
        return Map.of("said", memory.forget(id, null));
    }

    @GetMapping(value = "/faces/{id}.jpg", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> thumbnail(@PathVariable int id) {
        return faces.thumbnail(id).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/faces/{id}")
    public Map<String, Object> name(@PathVariable int id, @RequestBody Map<String, Object> body) {
        Object n = body.get("name");
        String was = faces.nameOf(id);
        String said = faces.name(id, n instanceof String s ? s : "");
        String now = faces.nameOf(id);
        if (said.startsWith("Named") && was != null) {
            // Their facts and voice follow the new name (merged into someone else: theirs).
            String to = now != null ? now : said.replaceFirst("^Named ", "").replaceFirst(" \\(the same person.*$", "").replaceFirst("\\.$", "");
            memory.renamed(was, to);
            voices.renamed(was, to);
        }
        return Map.of("ok", said.startsWith("Named"), "said", said);
    }

    @DeleteMapping("/faces/{id}")
    public Map<String, Object> remove(@PathVariable int id) {
        return Map.of("ok", faces.remove(id));
    }

    /** One reference picture of a person (a shot: what one of their fingerprints was learned from). */
    @GetMapping(value = "/faces/{id}/{file}.jpg", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> shot(@PathVariable int id, @PathVariable int file) {
        return faces.shotImage(id, file).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    /** A wrong or poor reference picture: dropped (the last one drops the person). */
    @DeleteMapping("/faces/{id}/{file}")
    public Map<String, Object> removeShot(@PathVariable int id, @PathVariable int file) {
        String said = faces.removeShot(id, file);
        return Map.of("ok", said.startsWith("Removed"), "said", said);
    }

    /** Not a face at all: ignored from now on, with whatever looks like it. */
    @PostMapping("/faces/{id}/notface")
    public Map<String, Object> notFace(@PathVariable int id) { return notFace(id, null); }

    @PostMapping("/faces/{id}/{file}/notface")
    public Map<String, Object> notFace(@PathVariable int id, @PathVariable Integer file) {
        String said = faces.notFace(id, file);
        return Map.of("ok", said.startsWith("Marked"), "said", said);
    }

    @GetMapping("/faces/not")
    public Map<String, Object> notFaces() { return Map.of("not", faces.notFaces()); }

    @GetMapping(value = "/faces/not/{n}.jpg", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> notFaceImage(@PathVariable int n) {
        return faces.notFaceImage(n).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    /** It was a face after all. */
    @DeleteMapping("/faces/not/{n}")
    public Map<String, Object> faceAfterAll(@PathVariable int n) { return Map.of("ok", faces.faceAfterAll(n)); }

    /** Someone else's picture: {"name": "Ana"} (new if nobody has it) or {"to": 7}. */
    @PostMapping("/faces/{id}/{file}/move")
    public Map<String, Object> moveShot(@PathVariable int id, @PathVariable int file, @RequestBody Map<String, Object> body) {
        Object n = body.get("name"), to = body.get("to");
        String said = faces.moveShot(id, file, n instanceof String s ? s : null, to instanceof Number x ? x.intValue() : null);
        return Map.of("ok", said.startsWith("Moved"), "said", said);
    }
}
