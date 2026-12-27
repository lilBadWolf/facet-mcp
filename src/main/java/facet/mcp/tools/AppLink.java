package facet.mcp.tools;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The app and browsers can't be called (no address to reach them at), so each keeps a request
 * waiting here (GET /facets/wait): it's answered at once when there's something for it (a
 * message: "nudge", so it checks in now; a look through its camera: "look" and an id; or someone
 * came into or left its room: "presence", see RoomWatch; or another Facet in its room began or
 * stopped talking: "room", see FacetTool.room), else
 * empty after WAIT_S, and the app asks again. A look's picture comes back on POST
 * /facets/picture; camera_look waits LOOK_S for it.
 */
@Service
public class AppLink {

    static final int WAIT_S = 25, LOOK_S = 8;
    static final long EVENT_KEEP_MS = 60_000;      // a presence event not collected by then is stale

    private final Map<String, CompletableFuture<Map<String, Object>>> waiting = new ConcurrentHashMap<>();
    private final Map<String, Deque<String>> looks = new ConcurrentHashMap<>();
    private final Map<String, Deque<Map<String, Object>>> events = new ConcurrentHashMap<>();   // presence, kept briefly
    private final Map<String, Deque<Map<String, Object>>> talk = new ConcurrentHashMap<>();     // the room's, between two waits
    static final long TALK_KEEP_MS = 15_000;
    private final Map<String, CompletableFuture<byte[]>> pictures = new ConcurrentHashMap<>();
    private final Map<String, Long> lastWait = new ConcurrentHashMap<>();

    private static String key(String client) { return client == null ? "" : client.trim().toLowerCase(Locale.ROOT); }

    /** The app's waiting request: answered when there's something for it, else empty after WAIT_S. */
    public synchronized CompletableFuture<Map<String, Object>> await(String client) {
        String k = key(client);
        lastWait.put(k, System.currentTimeMillis());
        CompletableFuture<Map<String, Object>> old = waiting.remove(k);
        if (old != null) old.complete(Map.of());                    // a newer request takes over
        Deque<String> q = looks.get(k);
        if (q != null && !q.isEmpty()) return CompletableFuture.completedFuture(Map.of("look", q.poll()));
        Deque<Map<String, Object>> said = talk.remove(k);           // all of it at once, in order
        if (said != null) {
            var fresh = said.stream().filter(e -> System.currentTimeMillis() - ((Number) e.get("at")).longValue() < TALK_KEEP_MS).toList();
            if (!fresh.isEmpty()) return CompletableFuture.completedFuture(Map.of("room", fresh));
        }
        Deque<Map<String, Object>> ev = events.get(k);
        while (ev != null && !ev.isEmpty()) {
            Map<String, Object> e = ev.poll();
            if (System.currentTimeMillis() - ((Number) e.getOrDefault("at", 0L)).longValue() < EVENT_KEEP_MS)
                return CompletableFuture.completedFuture(Map.of("presence", e));
        }
        CompletableFuture<Map<String, Object>> f = new CompletableFuture<Map<String, Object>>().completeOnTimeout(Map.of(), WAIT_S, TimeUnit.SECONDS);
        waiting.put(k, f);
        f.whenComplete((v, e) -> waiting.remove(k, f));
        return f;
    }

    /** Something waits for it (a message): it checks in now. */
    public void nudge(String client) { send(key(client), Map.of("nudge", true)); }

    /** Someone came into or left its room (RoomWatch): told now, or at its next wait within a minute. */
    public synchronized void presence(String client, Map<String, Object> event) {
        String k = key(client);
        Map<String, Object> e = new java.util.HashMap<>(event);
        e.put("at", System.currentTimeMillis());
        if (send(k, Map.of("presence", e))) return;
        Deque<Map<String, Object>> q = events.computeIfAbsent(k, x -> new ArrayDeque<>());
        while (q.size() >= 4) q.poll();
        q.add(e);
    }

    /** Another Facet in its room began or stopped talking (FacetTool.room): told now, or at its next wait. */
    public synchronized void room(String client, Map<String, Object> event) {
        String k = key(client);
        Map<String, Object> e = new java.util.HashMap<>(event);
        e.put("at", System.currentTimeMillis());
        if (!talk.containsKey(k) && send(k, Map.of("room", java.util.List.of(e)))) return;
        Deque<Map<String, Object>> q = talk.computeIfAbsent(k, x -> new ArrayDeque<>());
        while (q.size() >= 20) q.poll();
        q.add(e);
    }

    /** Whether the app has been waiting lately (it's on, and can be asked to look). */
    public boolean online(String client) {
        Long t = lastWait.get(key(client));
        return t != null && System.currentTimeMillis() - t < (WAIT_S + 15) * 1000L;
    }

    /** One picture from the app's camera (JPEG), within LOOK_S. */
    public byte[] look(String client) throws IOException {
        String k = key(client), id = UUID.randomUUID().toString();
        CompletableFuture<byte[]> pic = new CompletableFuture<>();
        pictures.put(id, pic);
        synchronized (this) {
            if (!send(k, Map.of("look", id))) looks.computeIfAbsent(k, x -> new ArrayDeque<>()).add(id);
        }
        try {
            return pic.get(LOOK_S, TimeUnit.SECONDS);
        } catch (Exception e) {
            synchronized (this) { Deque<String> q = looks.get(k); if (q != null) q.remove(id); }
            throw new IOException("the computer's camera didn't answer");
        } finally {
            pictures.remove(id);
        }
    }

    /** The app's answer to a look. */
    public boolean picture(String id, byte[] jpeg) {
        CompletableFuture<byte[]> f = pictures.get(id);
        return f != null && f.complete(jpeg);
    }

    private synchronized boolean send(String k, Map<String, Object> what) {
        CompletableFuture<Map<String, Object>> f = waiting.remove(k);
        return f != null && f.complete(what);
    }
}
