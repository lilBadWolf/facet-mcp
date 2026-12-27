package facet.mcp.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceEvent;
import javax.jmdns.ServiceInfo;
import javax.jmdns.ServiceListener;
import java.util.concurrent.CopyOnWriteArrayList;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Facets and camera nodes on the network. Each announces itself over mDNS as _facet._tcp
 * (port: its HTTP API) with TXT records: kind (face, camera, body), room, persona and pname (the
 * persona showing, for a face), caps (what it can do, comma-separated), desc (one line about it)
 * and snap (a camera's snapshot path, default /capture). A face's persona and room are read live
 * from its /api/info when asked, since they change.
 */
@Service
public class FacetNetwork {

    private static final Logger log = LoggerFactory.getLogger(FacetNetwork.class);
    static final String TYPE = "_facet._tcp.local.";

    public record Device(String name, String address, int port, String kind, String room, String persona,
                         String personaName, List<String> caps, String desc, String snap, boolean asleep) {
        public Device(String name, String address, int port, String kind, String room, String persona,
                      String personaName, List<String> caps, String desc, String snap) {
            this(name, address, port, kind, room, persona, personaName, caps, desc, snap, false);
        }
        public String base() { return "http://" + address + ":" + port; }
        /** A face that checks in over HTTP (the app, a browser): messages wait for it to collect them. */
        public boolean pull() { return address == null || address.isEmpty(); }
        public boolean face() { return "face".equals(kind); }
        public boolean camera() { return "camera".equals(kind) || caps.contains("camera"); }
        Device withLive(String room, String persona, String personaName, boolean asleep) {
            return new Device(name, address, port, kind, room, persona, personaName, caps, desc, snap, asleep);
        }
    }

    private final boolean enabled;
    private final Map<String, Device> manual = new ConcurrentHashMap<>();   // tests, or added by hand
    static final long CHECKED_IN_FOR = 90_000;   // an app that stops checking in is gone after this
    private final Map<String, Device> apps = new ConcurrentHashMap<>();     // faces that check in (pull)
    private final Map<String, Long> appSeen = new ConcurrentHashMap<>();
    // HTTP/1.1: a board's small server answers an HTTP/2 upgrade request with 400.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(1500)).build();
    private final ObjectMapper json = new ObjectMapper();
    private volatile JmDNS jmdns;
    private final List<Runnable> arrivals = new CopyOnWriteArrayList<>();

    /** Run when a Facet announces itself (comes on, or its announcement changes). */
    public void onArrive(Runnable r) { arrivals.add(r); }

    /** Tells everyone waiting on onArrive (a Facet checked in, or announced itself). */
    public void arrived() { for (Runnable r : arrivals) r.run(); }

    public FacetNetwork(@Value("${mcp.facets.discover:true}") boolean enabled) { this.enabled = enabled; }

    @PostConstruct
    void start() {
        if (!enabled) return;
        Thread t = new Thread(() -> {
            try {
                InetAddress at = lanAddress();
                jmdns = JmDNS.create(at, "mcp-server");
                jmdns.addServiceListener(TYPE, new ServiceListener() {
                    @Override public void serviceAdded(ServiceEvent e) { e.getDNS().requestServiceInfo(e.getType(), e.getName(), 1500); }
                    @Override public void serviceRemoved(ServiceEvent e) { listed = null; }
                    @Override public void serviceResolved(ServiceEvent e) {
                        listed = null;
                        log.info("Facet on the network: {}", e.getName());
                        arrived();
                    }
                });
                jmdns.list(TYPE, 3000);   // start listening; the cache fills from here on
                log.info("Looking for Facets (mDNS {}) on {}", TYPE, at.getHostAddress());
            } catch (Exception e) {
                log.warn("Can't look for Facets on the network: {}", e.getMessage());
            }
        }, "facet-mdns");
        t.setDaemon(true);
        t.start();
    }

    static final long LIST_FOR_MS = 60_000, LIST_FRESH_MS = 2_000;
    private record Listed(ServiceInfo[] services, long at) {}
    private volatile Listed listed;           // cleared when a device comes, changes or goes
    private final java.util.concurrent.atomic.AtomicBoolean listing = new java.util.concurrent.atomic.AtomicBoolean();

    /** What's announced. JmDNS can take 1.5 s to say (a device that left without a word), so a recent
     *  list is used as it is, and renewed for the next time meanwhile. */
    private ServiceInfo[] services(JmDNS j) {
        Listed l = listed;
        long age = l == null ? Long.MAX_VALUE : System.currentTimeMillis() - l.at();
        if (age > LIST_FOR_MS) {
            ServiceInfo[] got = j.list(TYPE, 1500);
            listed = new Listed(got, System.currentTimeMillis());
            return got;
        }
        if (age > LIST_FRESH_MS && listing.compareAndSet(false, true)) Thread.ofVirtual().name("facet-list").start(() -> {
            try { listed = new Listed(j.list(TYPE, 1500), System.currentTimeMillis()); }
            catch (RuntimeException e) { /* closing */ }
            finally { listing.set(false); }
        });
        return l.services();
    }

    @PreDestroy
    void stop() {
        try { if (jmdns != null) jmdns.close(); } catch (Exception ignored) { }
    }

    /** The first site-local IPv4 address of an interface that's up (the LAN, not Docker's bridges). */
    static InetAddress lanAddress() throws Exception {
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!ni.isUp() || ni.isLoopback() || ni.isVirtual() || ni.getName().startsWith("docker")
                    || ni.getName().startsWith("br-") || ni.getName().startsWith("veth")) continue;
            for (InetAddress a : Collections.list(ni.getInetAddresses()))
                if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a;
        }
        return InetAddress.getLocalHost();
    }

    public void add(Device d) { manual.put(d.name().toLowerCase(Locale.ROOT), d); }

    private final Map<String, String> owners = new ConcurrentHashMap<>();   // set by hand (tests)

    /** Tests, or by hand: this device belongs to that one (as its "facet" TXT record says). */
    public void setOwner(String device, String owner) { owners.put(device.toLowerCase(Locale.ROOT), owner); }

    /**
     * Who a camera or sensor belongs to: its "facet" TXT record (a Facet's name, or an EyeBot's for a
     * SenseBot in the same enclosure), "" when it belongs to nobody in particular.
     */
    public String ownerOf(String device) {
        if (device == null) return "";
        String o = owners.get(device.toLowerCase(Locale.ROOT));
        if (o != null) return o;
        JmDNS j = jmdns;
        if (j == null) return "";
        for (ServiceInfo info : services(j))
            if (info.getName().equalsIgnoreCase(device.trim())) return txt(info, "facet", "");
        Known k = known.get(device.trim().toLowerCase(Locale.ROOT));
        return k == null ? "" : k.owner;
    }

    /**
     * The app or a browser checking in (POST /facets/claim with its persona): it counts as a face
     * for CHECKED_IN_FOR. Returns true when it's new or something about it changed.
     */
    public boolean checkIn(String client, String persona, String personaName, String room, boolean asleep) {
        return checkIn(client, persona, personaName, room, asleep, false);
    }

    /** camera: it shares its webcam (camera_look asks it for a picture through AppLink). */
    public boolean checkIn(String client, String persona, String personaName, String room, boolean asleep, boolean camera) {
        String key = client.toLowerCase(Locale.ROOT);
        Device d = new Device(client, "", 0, "face", nz(room), nz(persona), nz(personaName),
                camera ? List.of("speak", "listen", "screen", "camera") : List.of("speak", "listen", "screen"), "", "", asleep);
        Long seen = appSeen.put(key, System.currentTimeMillis());
        Device was = apps.put(key, d);
        return was == null || seen == null || System.currentTimeMillis() - seen > CHECKED_IN_FOR || !was.equals(d);
    }

    private static String nz(String s) { return s == null ? "" : s.trim(); }

    /** The device with this name (announced, checked in or added by hand), live, if it's on. */
    public Optional<Device> byName(String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        return devices().stream().filter(d -> d.name().equalsIgnoreCase(name.trim())).findFirst().map(this::live);
    }

    /** Everything announced now (and anything added by hand), by name. */
    public List<Device> devices() {
        Map<String, Device> all = new ConcurrentHashMap<>();
        JmDNS j = jmdns;
        if (j != null) {
            for (ServiceInfo info : services(j)) {
                Device d = from(info);
                if (d != null) {
                    String key = d.name().toLowerCase(Locale.ROOT);
                    all.put(key, d);
                    known.put(key, new Known(d, txt(info, "facet", "")));
                }
                else reresolve(j, info.getName());   // came back (restarted) without an address: ask again
            }
            known.forEach((key, k) -> {
                if (all.containsKey(key)) return;
                if (k.up) all.put(key, k.device);
                stillOn(j, key, k);
            });
        }
        all.putAll(manual);
        long now = System.currentTimeMillis();
        apps.forEach((k, d) -> { if (now - appSeen.getOrDefault(k, 0L) <= CHECKED_IN_FOR) all.putIfAbsent(k, d); });
        List<Device> out = new ArrayList<>(all.values());
        out.sort(Comparator.comparing(Device::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    /**
     * A device announced before. Its announcement runs out when the renewals get lost on the way (Wi-Fi
     * drops multicast), though the device is on: then it's asked itself (/api/info), and stays listed
     * while it answers.
     */
    private static final class Known {
        volatile Device device;
        final String owner;
        volatile boolean up = true;
        volatile long asked, answered = System.currentTimeMillis();
        Known(Device device, String owner) { this.device = device; this.owner = owner; }
    }
    private final Map<String, Known> known = new ConcurrentHashMap<>();
    static final long ASK_EVERY = 30_000, GIVE_UP = Duration.ofDays(2).toMillis();

    /** Asks a device whose announcement ran out whether it's still on, in the background, now and then. */
    private void stillOn(JmDNS j, String key, Known k) {
        long now = System.currentTimeMillis();
        synchronized (k) {
            if (now - k.asked < ASK_EVERY) return;
            k.asked = now;
        }
        Device d = k.device;
        reresolve(j, d.name());
        Thread.ofVirtual().start(() -> {
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(d.base() + "/api/info"))
                        .timeout(Duration.ofSeconds(4)).GET().build(), HttpResponse.BodyHandlers.ofString());
                JsonNode n = r.statusCode() == 200 ? json.readTree(r.body()) : null;
                if (n != null && !n.path("name").asText(d.name()).equalsIgnoreCase(d.name())) {   // renamed, or another device's address now
                    known.remove(key, k);
                    return;
                }
                k.up = n != null;
                if (n != null) {
                    k.answered = System.currentTimeMillis();
                    k.device = d.withLive(n.path("room").asText(d.room()), d.persona(), d.personaName(), d.asleep());
                }
            } catch (Exception e) {
                k.up = false;
            }
            if (System.currentTimeMillis() - k.answered > GIVE_UP) known.remove(key, k);
        });
    }

    private final java.util.Set<String> resolving = ConcurrentHashMap.newKeySet();

    /** Asks the device itself for its address again, in the background, at most one ask per name at a time. */
    private void reresolve(JmDNS j, String name) {
        if (!resolving.add(name)) return;
        Thread.ofVirtual().start(() -> {
            try { j.requestServiceInfo(TYPE, name, true, 3000); }
            catch (Exception ignored) { }
            finally { resolving.remove(name); }
        });
    }

    static Device from(ServiceInfo info) {
        Inet4Address[] v4 = info.getInet4Addresses();
        if (v4.length == 0) return null;
        String kind = txt(info, "kind", "face");
        List<String> caps = Arrays.stream(txt(info, "caps", "").split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        return new Device(info.getName(), v4[0].getHostAddress(), info.getPort(), kind, txt(info, "room", ""),
                txt(info, "persona", ""), txt(info, "pname", ""), caps, txt(info, "desc", ""), txt(info, "snap", ""));
    }

    private static String txt(ServiceInfo info, String key, String dflt) {
        String v = info.getPropertyString(key);
        return v == null ? dflt : v.trim();
    }

    /** A face as it is right now: persona and room from its /api/info (the announcement's if it doesn't answer). */
    public Device live(Device d) {
        if (!d.face() || d.pull()) return d;
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(d.base() + "/api/info"))
                    .timeout(Duration.ofMillis(2000)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return d;
            JsonNode n = json.readTree(r.body());
            return d.withLive(n.path("room").asText(d.room()), n.path("persona").path("id").asText(d.persona()),
                    n.path("persona").path("name").asText(d.personaName()), n.path("asleep").asBoolean(false));
        } catch (Exception e) {
            return d;
        }
    }

    /** The faces as announced or checked in, without asking each board (quick; a board's asleep isn't known). */
    public List<Device> facesKnown() { return devices().stream().filter(Device::face).toList(); }

    /** The faces, live. */
    public List<Device> faces() {
        return devices().stream().filter(Device::face).map(this::live).toList();
    }

    /**
     * The face someone means: by its persona's name or id ("Viktor", "Mr. House" for "House"), its
     * room, or its own name.
     */
    public Optional<Device> findFace(String who) {
        if (who == null || who.isBlank()) return Optional.empty();
        String w = norm(who);
        List<Device> faces = faces();
        for (Device d : faces) if (norm(d.personaName()).equals(w) || norm(d.persona()).equals(w)) return Optional.of(d);
        for (Device d : faces) if (!w.isEmpty() && (norm(d.personaName()).contains(w) || w.contains(norm(d.persona())) && !norm(d.persona()).isEmpty()))
            return Optional.of(d);
        for (Device d : faces) if (norm(d.room()).equals(w) || norm(d.name()).equals(w)) return Optional.of(d);
        return Optional.empty();
    }

    public static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("^(the|mr|mrs|ms|dr)\\.?\\s+", "")
                .replaceAll("[^a-z0-9 ]", "").trim();
    }
}
