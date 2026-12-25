package facet.mcp.tools;

import facet.mcp.homeassistant.Integrations;
import facet.mcp.hub.JsonFile;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The cameras every Facet can look through: network cameras registered here (kept in
 * cameras.json), Home Assistant cameras picked in the app's Settings → Integrations, the app's
 * own webcam when it shares it, and camera nodes that announce themselves (_facet._tcp, kind camera). A look
 * fetches one picture, scales it to at most 1024 px, and returns it as MCP image content, which
 * the Facet brains pass to the vision model. The camera's answer is only ever used as a picture:
 * nothing else it sends comes back.
 */
@Service
public class CameraTool {

    public record Camera(String name, String url, String room, String description) {}

    static final int MAX_BYTES = 6 * 1024 * 1024, MAX_SIDE = 1024;

    private final Path file;
    private final FacetNetwork net;
    private final FaceIndex faces;            // null: no face recognition (tests)
    private final AppLink link;               // the app's webcam, when it shares it
    private final PeopleBoard people;         // who was seen where
    private final Integrations integrations;  // Home Assistant's cameras (null: none, tests)
    // HTTP/1.1: a board's small server answers an HTTP/2 upgrade request with 400.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    @org.springframework.beans.factory.annotation.Autowired
    public CameraTool(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir, FacetNetwork net,
                      FaceIndex faces, AppLink link, PeopleBoard people, Integrations integrations) {
        this.file = Path.of(dataDir, "cameras.json");
        this.integrations = integrations;
        this.net = net;
        this.faces = faces;
        this.link = link;
        this.people = people;
    }

    CameraTool(String dataDir, FacetNetwork net, FaceIndex faces, AppLink link, PeopleBoard people) {
        this(dataDir, net, faces, link, people, null);
    }

    CameraTool(String dataDir, FacetNetwork net) { this(dataDir, net, null, new AppLink(), new PeopleBoard()); }

    static final String APP = "app:";         // a camera on the app or a browser, reached through AppLink
    static final String HA = "ha:";           // a Home Assistant camera entity, through Integrations

    /** Registered ones first, in the order added, then camera nodes found on the network. */
    public synchronized List<Camera> all() {
        List<Camera> out = new ArrayList<>(JsonFile.read(file, Camera.class));
        if (integrations != null) for (Integrations.Cam c : integrations.haCameras())
            if (out.stream().noneMatch(o -> o.name().equalsIgnoreCase(c.name())))
                out.add(new Camera(c.name(), HA + c.entity(), c.room(), ""));
        for (FacetNetwork.Device d : net.devices()) {
            if (!d.camera()) continue;
            if (d.pull()) {                   // the app's webcam: it asks the app for a frame
                if (out.stream().noneMatch(c -> c.name().equalsIgnoreCase(d.name())))
                    out.add(new Camera(d.name(), APP + d.name(), d.room(), "the webcam on the Facet app \"" + d.name() + "\""));
                continue;
            }
            String url = d.base() + (d.snap().isEmpty() ? "/capture" : (d.snap().startsWith("/") ? d.snap() : "/" + d.snap()));
            if (out.stream().anyMatch(c -> c.name().equalsIgnoreCase(d.name()) || c.url().equals(url))) continue;
            out.add(new Camera(d.name(), url, d.room(), d.desc()));
        }
        return out;
    }

    /** By name (or room); the first camera when none is named. */
    public Optional<Camera> find(String name) {
        List<Camera> all = all();
        if (name == null || name.isBlank()) return all.stream().findFirst();
        String w = FacetNetwork.norm(name).replaceAll("\\s*camera$", "");
        for (Camera c : all) if (FacetNetwork.norm(c.name()).equals(w)) return Optional.of(c);
        for (Camera c : all) if (FacetNetwork.norm(c.room()).equals(w)) return Optional.of(c);
        for (Camera c : all) if (FacetNetwork.norm(c.name()).contains(w) && !w.isEmpty()) return Optional.of(c);
        return Optional.empty();
    }

    static String describe(Camera c) {
        return "- \"" + c.name() + "\"" + (c.room() == null || c.room().isBlank() ? "" : ", in the " + c.room())
                + (c.description() == null || c.description().isBlank() ? "" : ": " + c.description());
    }

    @Tool(name = "camera_list", description = "List the cameras you can look through with camera_look: their names, "
            + "the rooms they're in and what they show.")
    public String list() {
        List<Camera> all = all();
        if (all.isEmpty()) return "No cameras are set up yet.";
        return all.stream().map(CameraTool::describe).collect(Collectors.joining("\n"));
    }

    @Tool(name = "camera_register", description = "Add a network camera so every Facet can look through it. Its "
            + "address must answer with one JPEG picture, e.g. an ESP32 camera's http://<its address>/capture.")
    public synchronized String register(@ToolParam(description = "A short name, e.g. Kitchen or Front door") String name,
                                        @ToolParam(description = "The snapshot address (http or https)") String url,
                                        @ToolParam(description = "The room it's in", required = false) String room,
                                        @ToolParam(description = "What it shows, in a few words", required = false) String description) {
        if (name == null || name.isBlank() || name.length() > 40) return "Give the camera a short name.";
        URI u;
        try { u = URI.create(url == null ? "" : url.trim()); } catch (IllegalArgumentException e) { return "That isn't a web address."; }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("http") || scheme.equals("https")) || u.getHost() == null) return "The address must start with http:// or https://.";
        List<Camera> list = JsonFile.read(file, Camera.class);
        list.removeIf(c -> c.name().equalsIgnoreCase(name.trim()));
        list.add(new Camera(name.trim(), u.toString(), room == null ? "" : room.trim(), description == null ? "" : description.trim()));
        JsonFile.write(file, list);
        return "Added the camera \"" + name.trim() + "\".";
    }

    @Tool(name = "camera_forget", description = "Remove a network camera added with camera_register.")
    public synchronized String forget(@ToolParam(description = "The camera's name") String name) {
        List<Camera> list = JsonFile.read(file, Camera.class);
        if (!list.removeIf(c -> c.name().equalsIgnoreCase(name == null ? "" : name.trim())))
            return "No camera called \"" + name + "\" was added here (cameras that announce themselves can't be removed).";
        JsonFile.write(file, list);
        return "Removed the camera \"" + name + "\".";
    }

    /** One picture from the camera, as base64 JPEG at most MAX_SIDE px on its longer side. */
    public String snapshot(Camera c) throws IOException, InterruptedException {
        if (c.url().startsWith(APP)) {
            if (link == null) throw new IOException("it can't be reached");
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(link.look(c.url().substring(APP.length()))));
            if (img == null) throw new IOException("the computer's camera didn't send a picture");
            return Base64.getEncoder().encodeToString(jpeg(scaled(img), 0.85f));
        }
        if (c.url().startsWith(HA)) {
            if (integrations == null) throw new IOException("Home Assistant isn't connected");
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(integrations.haSnapshot(c.url().substring(HA.length()))));
            if (img == null) throw new IOException("Home Assistant didn't send a picture");
            return Base64.getEncoder().encodeToString(jpeg(scaled(img), 0.85f));
        }
        HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(URI.create(c.url())).timeout(Duration.ofSeconds(8)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        byte[] bytes;
        try (InputStream in = r.body()) {
            if (r.statusCode() != 200) throw new IOException("the camera answered " + r.statusCode());
            bytes = in.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) throw new IOException("the picture is too big");
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
        if (img == null) throw new IOException("the camera didn't send a picture");
        return Base64.getEncoder().encodeToString(jpeg(scaled(img), 0.85f));
    }

    static BufferedImage scaled(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        double s = Math.min(1.0, (double) MAX_SIDE / Math.max(w, h));
        int nw = Math.max(1, (int) Math.round(w * s)), nh = Math.max(1, (int) Math.round(h * s));
        BufferedImage out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);   // JPEG: no alpha
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img, 0, 0, nw, nh, null);
        g.dispose();
        return out;
    }

    static byte[] jpeg(BufferedImage img, float quality) throws IOException {
        ImageWriter w = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(bo)) {
            w.setOutput(out);
            ImageWriteParam p = w.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(quality);
            w.write(null, new IIOImage(img, null, null), p);
        } finally {
            w.dispose();
        }
        return bo.toByteArray();
    }

    /** What camera_look answers for a camera (or room) by name, with nobody in particular asking. */
    public McpSchema.CallToolResult look(String name) { return look(name, "", ""); }

    /**
     * What camera_look answers: a line saying which camera and who is in view, then the picture; or
     * why not. facet, room: who is asking and where it is (the Facet adds them, not the model). With
     * no camera named it looks around its own room, never another one.
     */
    public McpSchema.CallToolResult look(String name, String facet, String room) {
        String who = facet == null ? "" : facet.trim(), in = roomOf(who, room), w = FacetNetwork.norm(name == null ? "" : name);
        List<Camera> all = all();
        boolean here = w.isEmpty() || HERE.contains(w) || (!in.isEmpty() && w.equals(FacetNetwork.norm(in)));
        if (all.isEmpty()) return text("No cameras are set up yet: say you can't see.", false);
        if (here && who.isEmpty() && in.isEmpty() && all.size() > 1)
            return text("Say which camera to look through: " + names(all) + ".", false);
        Optional<Camera> one = here && all.size() == 1 && who.isEmpty() && in.isEmpty() ? Optional.of(all.get(0)) : Optional.empty();
        if (one.isEmpty() && !here) one = all.stream().filter(c -> FacetNetwork.norm(c.name()).equals(w)).findFirst();
        if (one.isEmpty()) {
            String place = here ? in : all.stream().map(Camera::room).filter(r -> r != null && !r.isBlank() && FacetNetwork.norm(r).equals(w)).findFirst().orElse("");
            if (here || !place.isEmpty()) {
                List<Camera> there = around(place, here ? who : "");
                if (there.isEmpty()) return text(in.isEmpty()
                        ? "You have no camera, and which room you're in isn't set: say you can't see from here. Don't use another room's camera."
                        : "There's no camera in the " + in + ": say you can't see from here. Don't use another room's camera.", false);
                List<View> seen = views(there, here ? who : "", null);
                if (here) lightUp(seen, there, who);
                return answer(seen, place, there);
            }
            one = find(name);
        }
        if (one.isEmpty()) return text("No camera called \"" + name + "\". Cameras: " + names(all) + ".", false);
        return answer(views(List.of(one.get()), "", null), one.get().room(), List.of(one.get()));
    }

    /** Words a model puts for "right here" instead of leaving the camera out. */
    private static final java.util.Set<String> HERE = java.util.Set.of("here", "this room", "room", "user", "me", "myself", "default", "current", "front", "current room");

    /** How much bigger another camera has to see a face for it to be the better view. */
    static final double BETTER = 1.3;
    static final int DARK = 35;                // average brightness (0-255) too dark to make much out
    /** A room's cameras get this long after the first one answers; with none answering, LAST_WAIT_S. */
    static final double ROOM_WAIT_S = 2, LAST_WAIT_S = 9;
    static final long SLOW_FOR_MS = 10 * 60_000;
    /** Cameras that didn't answer in time, and when: nobody waits for them again for a while. */
    private final Map<String, Long> slow = new java.util.concurrent.ConcurrentHashMap<>();

    /** What one camera sees: own = the asking Facet's; seen = the faces; light = average brightness. */
    record View(Camera cam, byte[] jpeg, List<FaceIndex.Seen> seen, boolean own, int light, int width) {
        /** The biggest face, in pixels. A webcam's picture comes scaled down: as if it hadn't been. */
        int face() {
            int px = seen.stream().mapToInt(FaceIndex.Seen::px).max().orElse(0);
            return cam.url().startsWith(APP) && width > 0 && width < MAX_SIDE ? px * MAX_SIDE / width : px;
        }
        String room() { return cam.room() == null ? "" : cam.room(); }
    }

    /** What the app gets back for a look with its own webcam (POST /cameras/look). */
    public record Looked(boolean own, String camera, String text, List<FaceIndex.Seen> faces, String picture) {}

    /** The app looks: jpeg is what its own webcam sees, unless a camera in its room sees better. */
    public Looked look(byte[] jpeg, String facet, String room) {
        String in = roomOf(facet, room);
        // Its own webcam, shared, is the picture it just sent.
        List<Camera> others = around(in, facet).stream().filter(c -> !c.url().equalsIgnoreCase(APP + facet)).toList();
        View mine = view(new Camera(facet, APP + facet, in, ""), jpeg, true);
        List<View> all = views(others, facet, mine);
        lightUp(all, others, facet);
        View best = best(all);
        List<FaceIndex.Seen> seen = keep(best, all);
        return new Looked(best == mine, best.cam().name(), says(best, seen, all), seen,
                best == mine ? null : "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(best.jpeg()));
    }

    /** The asking Facet's room: as it says, else as it announced itself. */
    private String roomOf(String facet, String room) {
        if (room != null && !room.isBlank()) return room.trim();
        if (facet == null || facet.isBlank()) return "";
        return net.byName(facet).map(FacetNetwork.Device::room).filter(r -> r != null).orElse("").trim();
    }

    /** The cameras in a room, and the Facet's own wherever they are: its own first. */
    List<Camera> around(String room, String facet) {
        String r = FacetNetwork.norm(room == null ? "" : room);
        List<Camera> out = new ArrayList<>(), rest = new ArrayList<>();
        for (Camera c : all()) {
            if (owns(facet, c)) out.add(c);
            else if (!r.isEmpty() && c.room() != null && FacetNetwork.norm(c.room()).equals(r)) rest.add(c);
        }
        out.addAll(rest);
        return out;
    }

    /** Its own webcam, or a camera assigned to it. */
    private boolean owns(String facet, Camera c) {
        if (facet == null || facet.isBlank()) return false;
        return c.url().equalsIgnoreCase(APP + facet) || facet.trim().equalsIgnoreCase(net.ownerOf(c.name()));
    }

    /** All of them at once. A slow camera is left out once another has answered. */
    private List<View> views(List<Camera> cams, String facet, View mine) {
        List<View> out = new ArrayList<>();
        if (mine != null) out.add(mine);
        List<java.util.concurrent.CompletableFuture<View>> looks = new ArrayList<>();
        for (Camera c : cams) {
            var f = new java.util.concurrent.CompletableFuture<View>();
            looks.add(f);
            Thread.ofVirtual().name("look-" + c.name()).start(() -> {
                try { f.complete(view(c, Base64.getDecoder().decode(snapshot(c)), owns(facet, c))); }
                catch (Exception e) { f.completeExceptionally(e); }
            });
        }
        long start = System.nanoTime(), first = mine != null ? start : 0;
        while (true) {
            boolean waiting = false, late = false;
            for (int i = 0; i < looks.size(); i++) {
                if (!looks.get(i).isDone()) { if (isSlow(cams.get(i))) late = true; else waiting = true; }
                else if (first == 0 && !looks.get(i).isCompletedExceptionally()) first = System.nanoTime();
            }
            long now = System.nanoTime();
            if (!waiting && (!late || first != 0)) break;
            if (now - start > LAST_WAIT_S * 1e9 || (first != 0 && now - first > ROOM_WAIT_S * 1e9)) break;
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        for (int i = 0; i < looks.size(); i++) {
            var f = looks.get(i);
            if (!f.isDone() || f.isCompletedExceptionally()) slow.put(cams.get(i).name(), System.currentTimeMillis());
            else slow.remove(cams.get(i).name());
        }
        for (var f : looks) if (f.isDone() && !f.isCompletedExceptionally()) out.add(f.join());
        return out;
    }

    /**
     * Too dark in the asking Facet's room, and nobody's face to be seen: the room's EyeBots look again
     * with their light on, for that one picture (/capture?light=1; other cameras are left alone). Only
     * for the room someone is asking in: a light coming on in another one could wake somebody.
     */
    private void lightUp(List<View> all, List<Camera> cams, String facet) {
        View best = best(all);
        if (best == null || best.light() >= DARK || best.face() > 0) return;
        List<Camera> lit = cams.stream().filter(this::hasLight)
                .map(c -> new Camera(c.name(), c.url() + "?light=1", c.room(), c.description())).toList();
        if (!lit.isEmpty()) all.addAll(views(lit, facet, null));
    }

    /** A camera board that announced itself with its plain /capture (an EyeBot). */
    private boolean hasLight(Camera c) {
        return c.url().startsWith("http") && c.url().endsWith("/capture")
                && net.devices().stream().anyMatch(d -> !d.pull() && "camera".equals(d.kind()) && c.url().equals(d.base() + "/capture"));
    }

    private boolean isSlow(Camera c) {
        Long at = slow.get(c.name());
        return at != null && System.currentTimeMillis() - at < SLOW_FOR_MS;
    }

    private View view(Camera c, byte[] jpeg, boolean own) {
        int light = 255, width = 0;
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(jpeg));
            if (img != null) { light = light(img); width = img.getWidth(); }
        } catch (IOException e) { /* the vision model may still read it */ }
        return new View(c, jpeg, faces != null && faces.ready() ? faces.peek(jpeg) : List.of(), own, light, width);
    }

    static int light(BufferedImage img) {
        long sum = 0;
        int n = 0;
        for (int y = 0; y < img.getHeight(); y += 16) for (int x = 0; x < img.getWidth(); x += 16, n++) {
            int p = img.getRGB(x, y);
            sum += ((p >> 16 & 255) + (p >> 8 & 255) + (p & 255)) / 3;
        }
        return n == 0 ? 0 : (int) (sum / n);
    }

    /**
     * The view to use: the Facet's own, unless another camera sees someone clearly better (a face
     * BETTER times as big, or one where its own sees none). With nobody's face in view: its own, then
     * a computer's webcam, then the widest picture; a dark one last.
     */
    static View best(List<View> all) {
        return all.stream().max(java.util.Comparator.<View>comparingDouble(v -> v.face() * (v.own() ? BETTER : 1))
                .thenComparing(v -> v.light() >= DARK).thenComparing(View::own)
                .thenComparing(v -> v.cam().url().startsWith(APP)).thenComparingInt(View::width)).orElse(null);
    }

    /** The picked view goes to the face catalog (it's the last look: "remember me, I'm Sam"), as does
     *  another camera's when only it sees someone nobody can name; and everyone known by any camera
     *  is noted as here. */
    private List<FaceIndex.Seen> keep(View best, List<View> all) {
        List<FaceIndex.Seen> seen = faces != null && faces.ready() ? faces.identifyAsked(best.jpeg(), best.cam().name()) : best.seen();
        if (faces != null && faces.ready() && unnamedElsewhere(seen, all.stream().filter(v -> v != best).map(View::seen).toList()) > 0)
            all.stream().filter(v -> v != best).max(java.util.Comparator.comparingInt(v -> v.seen().size()))
                    .ifPresent(v -> faces.alsoSeen(v.jpeg(), v.cam().name()));
        if (people != null) for (View v : all) people.look(v.cam().name(), v.cam().room(), v == best ? seen : v.seen());
        return seen;
    }

    /** Who's here: the picture's people, then anyone only another camera in the room can see. */
    String says(View best, List<FaceIndex.Seen> seen, List<View> all) {
        if (faces == null || !faces.ready()) return "";
        List<List<FaceIndex.Seen>> elsewhere = all.stream().filter(v -> v != best).map(View::seen).toList();
        return FaceIndex.describe(seen) + others(seen, elsewhere) + FaceIndex.group(seen, (int) unnamedElsewhere(seen, elsewhere));
    }

    static String others(List<FaceIndex.Seen> seen, List<List<FaceIndex.Seen>> elsewhere) {
        java.util.Set<String> known = new java.util.LinkedHashSet<>(), more = new java.util.LinkedHashSet<>();
        for (FaceIndex.Seen s : seen) if (s.name() != null) known.add(s.name());
        for (List<FaceIndex.Seen> v : elsewhere) for (FaceIndex.Seen s : v) if (s.name() != null && !known.contains(s.name())) more.add(s.name());
        long strangers = seen.stream().filter(s -> s.name() == null).count();
        String out = more.isEmpty() ? "" : " Also in the room, seen from another side: " + String.join(", ", more)
                + (strangers > 0 ? " (perhaps who you couldn't place)" : "") + ".";
        long extra = unnamedElsewhere(seen, elsewhere);
        return extra <= 0 ? out : out + " And " + (extra == 1 ? "someone" : extra + " people") + " you don't know, out of this picture.";
    }

    /** How many people nobody can name only another camera sees: when it counts more people than the
     *  picture's and everyone known by name. */
    static long unnamedElsewhere(List<FaceIndex.Seen> seen, List<List<FaceIndex.Seen>> elsewhere) {
        java.util.Set<String> known = new java.util.HashSet<>();
        for (FaceIndex.Seen s : seen) if (s.name() != null) known.add(s.name());
        for (List<FaceIndex.Seen> v : elsewhere) for (FaceIndex.Seen s : v) if (s.name() != null) known.add(s.name());
        int most = elsewhere.stream().mapToInt(List::size).max().orElse(0);
        return Math.max(0, most - known.size() - seen.stream().filter(s -> s.name() == null).count());
    }

    private McpSchema.CallToolResult answer(List<View> all, String room, List<Camera> asked) {
        String where = room == null || room.isBlank() ? "" : ", in the " + room;
        View best = best(all);
        if (best == null) return text("The \"" + names(asked) + "\" camera" + (asked.size() > 1 ? "s aren't" : " isn't")
                + " working. Say you can't see through " + (asked.size() > 1 ? "them" : "it") + " right now.", false);
        String who = says(best, keep(best, all), all);
        if (best.light() < DARK) who = (who + " It's dark there: say so if you can't make things out.").trim();
        else if (best.cam().url().endsWith("?light=1")) who = (who + " It was dark, so its light came on for this picture.").trim();
        return new McpSchema.CallToolResult(List.of(
                new McpSchema.TextContent("(This is what the \"" + best.cam().name() + "\" camera" + where + " sees right now."
                        + (who.isEmpty() ? "" : " " + who) + ")"),
                new McpSchema.ImageContent((McpSchema.Annotations) null, Base64.getEncoder().encodeToString(best.jpeg()), "image/jpeg")), false);
    }

    private static String names(List<Camera> list) { return list.stream().map(Camera::name).collect(Collectors.joining(", ")); }

    private static McpSchema.CallToolResult text(String s, boolean error) {
        return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(s)), error);
    }

    /** camera_look as a SyncToolSpecification (ToolHub registers it), so it can answer with an image. */
    public static McpServerFeatures.SyncToolSpecification lookSpec(CameraTool cameras) {
        McpSchema.JsonSchema schema = new McpSchema.JsonSchema("object",
                Map.of("camera", Map.of("type", "string",
                        "description", "Another camera or room, by name (see camera_list), only when the user asks about that place. "
                                + "Leave it out to see the room you're in.")),
                List.of(), false, null, null);
        McpSchema.Tool tool = new McpSchema.Tool("camera_look", "Look through a camera",
                "See the room you're in right now, and who is there by name, or look through another of the house's "
                        + "cameras (see camera_list). Use it whenever the user asks what you see, what they're holding, "
                        + "wearing or showing you, whether you recognize them or everyone here, what's happening "
                        + "somewhere, who is at the door, or to check on a room.",
                schema, null, null, null);
        return new McpServerFeatures.SyncToolSpecification(tool,
                (exchange, args) -> cameras.look(str(args, "camera"), str(args, "facet"), str(args, "room")));
    }

    private static String str(Map<String, Object> args, String key) { return args != null && args.get(key) instanceof String s ? s : ""; }
}
