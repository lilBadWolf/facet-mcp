package facet.mcp.hub;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Peer sync over HTTP (see Sync): GET /sync/changes?since=N for a peer, with the shared key in
 * X-Sync-Key; GET /sync/music, this server's own songs for a peer's copies (MusicCopy), with the key too;
 * GET /sync/status (open: who the peers are and whether they answer, no data).
 */
@RestController
public class SyncController {

    private final Sync sync;
    private final MusicController music;

    public SyncController(Sync sync, MusicController music) { this.sync = sync; this.music = music; }

    @GetMapping("/sync/music")
    public ResponseEntity<?> music(@RequestHeader(value = "X-Sync-Key", required = false) String key) {
        if (!sync.on()) return ResponseEntity.notFound().build();
        if (!sync.keyOk(key)) return ResponseEntity.status(401).body(Map.of("said", "That needs the sync key."));
        if (!music.hasOwn()) return ResponseEntity.notFound().build();
        var own = music.own();
        return own == null ? ResponseEntity.status(503).body(Map.of("said", "The music folder can't be read now.")) : ResponseEntity.ok(own);
    }

    @GetMapping("/sync/changes")
    public ResponseEntity<?> changes(@RequestParam(defaultValue = "0") long since,
                                     @RequestHeader(value = "X-Sync-Key", required = false) String key) {
        if (!sync.on()) return ResponseEntity.notFound().build();
        if (!sync.keyOk(key)) return ResponseEntity.status(401).body(Map.of("said", "That needs the sync key."));
        return ResponseEntity.ok(sync.changes(since));
    }

    @GetMapping("/sync/status")
    public Map<String, Object> status() { return sync.status(); }
}
