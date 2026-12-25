package facet.mcp.hub;

import facet.mcp.tools.PeopleBoard;
import facet.mcp.tools.RoomMemory;
import facet.mcp.tools.VoiceIndex;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The voices over plain HTTP (VoiceIndex): POST /voices/identify (a turn's speech, as a WAV: who
 * said it), and for the People page: GET /voices, POST /voices/enroll?name= (a sample recorded by
 * hand), POST /voices/{id} {"name": "Sam"}, DELETE /voices/{id}, GET /voices/clips/{clip}.wav,
 * DELETE /voices/clips/{clip}.
 */
@RestController
public class VoiceController {

    private static final int MAX_BYTES = 4 * 1024 * 1024;

    private final VoiceIndex voices;
    private final PeopleBoard people;
    private final RoomMemory rooms;

    public VoiceController(VoiceIndex voices, PeopleBoard people, RoomMemory rooms) {
        this.rooms = rooms;
        this.voices = voices;
        this.people = people;
    }

    /**
     * Who said this: {name, id, like, speech, known}. client and room: the Facet that heard it
     * (a known voice puts them in its room, as a face does); present: the known people its camera
     * sees now, comma-separated (an unnamed voice heard with one of them, again and again, is theirs).
     */
    @PostMapping(value = "/voices/identify", consumes = {"audio/wav", "audio/x-wav", "audio/wave", MediaType.APPLICATION_OCTET_STREAM_VALUE})
    public Map<String, Object> identify(@RequestBody byte[] wav, @RequestParam(required = false) String client,
                                        @RequestParam(required = false) String room,
                                        @RequestParam(required = false) String present) {
        rooms.talking();                      // a turn: the camera looks wait
        Map<String, Object> out = new LinkedHashMap<>();
        if (wav.length > MAX_BYTES || !voices.ready()) { out.put("known", false); return out; }
        List<String> with = present == null || present.isBlank() ? List.of() : Arrays.stream(present.split(",")).map(String::trim).toList();
        VoiceIndex.Heard h = voices.identify(wav, client == null ? "" : client, with);
        if (h.name() != null && client != null && !client.isBlank()) people.seen(h.name(), client, room);
        out.put("name", h.name());
        out.put("id", h.id());
        out.put("like", h.like());
        out.put("speech", h.speech());
        out.put("known", h.known());
        return out;
    }

    /** A sample recorded by hand: {said, name, added, ask}; ask = no match, send it again with ?name=. */
    @PostMapping(value = "/voices/enroll", consumes = {"audio/wav", "audio/x-wav", "audio/wave", MediaType.APPLICATION_OCTET_STREAM_VALUE})
    public Object enroll(@RequestBody byte[] wav, @RequestParam(required = false) String name,
                         @RequestParam(required = false) String from) {
        if (wav.length > MAX_BYTES) return Map.of("said", "That recording is too long.");
        if (!voices.ready()) return Map.of("said", "Voice recognition isn't running on the tool server.");
        return voices.enroll(wav, name, from == null || from.isBlank() ? "added by hand" : from);
    }

    @GetMapping("/voices")
    public Map<String, Object> catalog() {
        return Map.of("ready", voices.ready(), "voices", voices.catalog());
    }

    @PostMapping("/voices/{id}")
    public Map<String, Object> name(@PathVariable int id, @RequestBody Map<String, Object> body) {
        String said = voices.name(id, body.get("name") instanceof String s ? s : "");
        return Map.of("ok", said.startsWith("Named"), "said", said);
    }

    @DeleteMapping("/voices/{id}")
    public Map<String, Object> remove(@PathVariable int id) {
        return Map.of("ok", voices.remove(id));
    }

    @GetMapping(value = "/voices/clips/{clip}.wav", produces = "audio/wav")
    public ResponseEntity<byte[]> clip(@PathVariable int clip) {
        return voices.clipSound(clip).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/voices/clips/{clip}")
    public Map<String, Object> removeClip(@PathVariable int clip) {
        String said = voices.removeClip(clip);
        return Map.of("ok", said.startsWith("Removed"), "said", said);
    }
}
