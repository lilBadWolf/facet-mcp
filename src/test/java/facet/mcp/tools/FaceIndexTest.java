package facet.mcp.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The face catalog with the real models: runs where they are (the data folder's faces/) and two
 * sample photos are given in FACE_TEST_DIR (OpenCV's samples/data lena.jpg and messi5.jpg).
 */
class FaceIndexTest {

    static final Path MODELS = Path.of(System.getenv().getOrDefault("FACE_MODELS_DIR",
            System.getProperty("user.home") + "/.local/share/facet-mcp/faces"));
    static final String PHOTOS = System.getenv("FACE_TEST_DIR");

    @Test
    void whatIsntAFaceIsntSeenAgain(@TempDir Path dir) throws Exception {
        assumeTrue(PHOTOS != null && Files.exists(MODELS.resolve("face_recognition_sface_2021dec.onnx")), "no models or photos here");
        Path faces = Files.createDirectories(dir.resolve("faces"));
        for (String m : List.of("face_detection_yunet_2023mar.onnx", "face_recognition_sface_2021dec.onnx"))
            Files.copy(MODELS.resolve(m), faces.resolve(m));
        FaceIndex idx = new FaceIndex(dir.toString());
        byte[] lena = Files.readAllBytes(Path.of(PHOTOS, "lena.jpg")), messi = Files.readAllBytes(Path.of(PHOTOS, "messi5.jpg"));
        int other = idx.identifyAsked(messi, "").size();
        int people = idx.catalog().size();
        int id = idx.identify(lena, "Desk").get(0).id();
        assertEquals("No such picture.", idx.notFace(id, 99));
        assertEquals("Marked as not a face.", idx.notFace(id, null));
        assertEquals(people, idx.catalog().size());
        assertTrue(idx.identify(lena).isEmpty() && idx.peek(lena).isEmpty(), "not seen, not counted");
        assertEquals(other, idx.identify(messi).size(), "others still are");
        FaceIndex again = new FaceIndex(dir.toString());
        assertTrue(again.identify(lena).isEmpty(), "after a restart too");
        var marked = again.notFaces();
        assertEquals(1, marked.size());
        assertEquals("Desk", marked.get(0).get("from"));
        int n = (Integer) marked.get(0).get("id");
        assertTrue(again.notFaceImage(n).isPresent());
        assertTrue(again.faceAfterAll(n));
        assertEquals(1, again.identify(lena).size(), "a face after all");
    }

    @Test
    void catalogsNamesAndKnowsAgain(@TempDir Path dir) throws Exception {
        assumeTrue(PHOTOS != null && Files.exists(MODELS.resolve("face_recognition_sface_2021dec.onnx")), "no models or photos here");
        Path faces = Files.createDirectories(dir.resolve("faces"));
        for (String m : List.of("face_detection_yunet_2023mar.onnx", "face_recognition_sface_2021dec.onnx"))
            Files.copy(MODELS.resolve(m), faces.resolve(m));
        FaceIndex idx = new FaceIndex(dir.toString());
        assertTrue(idx.ready());
        byte[] lena = Files.readAllBytes(Path.of(PHOTOS, "lena.jpg")), messi = Files.readAllBytes(Path.of(PHOTOS, "messi5.jpg"));

        List<FaceIndex.Seen> first = idx.identify(lena);
        assertEquals(1, first.size(), first.toString());
        assertEquals("People you see: someone you don't know.", FaceIndex.describe(first));
        assertTrue(idx.thumbnail(first.get(0).id()).isPresent(), "a thumbnail to review");

        List<FaceIndex.Seen> again = idx.identify(lena);
        assertEquals(first.get(0).id(), again.get(0).id(), "the same entry, not a new one");
        assertEquals("People you see: someone you've seen before but don't know the name of.", FaceIndex.describe(again));

        assertEquals("Got it: that's Lena.", idx.remember("Lena", null));
        assertEquals("People you see: Lena.", FaceIndex.describe(idx.identify(lena)));
        assertTrue(idx.list().contains("You know: Lena."));

        // Someone else is not Lena (messi5.jpg's face is small: matched, maybe not catalogued).
        for (FaceIndex.Seen s : idx.identify(messi)) assertNotEquals("Lena", s.name(), s.toString());

        // Reference pictures: each shot has one; a wrong one moves to the right person, or goes.
        var entry = idx.catalog().stream().filter(m -> "Lena".equals(m.get("name"))).findFirst().orElseThrow();
        @SuppressWarnings("unchecked") var shots = (List<java.util.Map<String, Object>>) entry.get("shots");
        assertFalse(shots.isEmpty());
        int file = (Integer) shots.get(0).get("file");
        assertTrue(idx.shotImage(first.get(0).id(), file).isPresent(), "a reference picture");
        idx.identify(lena, "Desk");
        assertEquals("Moved to Someone Else.", idx.moveShot(first.get(0).id(), file, "Someone Else", null));
        var moved = idx.catalog().stream().filter(m -> "Someone Else".equals(m.get("name"))).findFirst().orElseThrow();
        assertTrue(idx.shotImage((Integer) moved.get("id"), 1).isPresent(), "the picture moved with it");
        assertTrue(idx.removeShot((Integer) moved.get("id"), 1).startsWith("Removed"));
        assertTrue(idx.catalog().stream().noneMatch(m -> "Someone Else".equals(m.get("name"))), "its only picture gone: gone");
        // Lena's other shots (if any) still know her; give her one back to go on.
        idx.identify(lena);
        if (idx.catalog().stream().noneMatch(m -> "Lena".equals(m.get("name")))) { idx.identify(lena); idx.remember("Lena", null); }

        // Reviewed on the People page: a name another entry has merges them; forgetting removes it.
        int id = (Integer) idx.catalog().stream().filter(m -> "Lena".equals(m.get("name"))).findFirst().orElseThrow().get("id");
        assertTrue(idx.name(id, "Lena S").startsWith("Named"));
        assertTrue(new FaceIndex(dir.toString()).catalog().stream().anyMatch(m -> "Lena S".equals(m.get("name"))), "saved");
        assertEquals("Forgotten: Lena S.", idx.forget("lena s"));
        assertTrue(idx.thumbnail(id).isEmpty());
    }

    @Test
    void whoeverIsPointedOutIsKept(@TempDir Path dir) throws Exception {
        assertTrue(FaceIndex.startsEntry(false, 50, 0.8f, 0.1), "someone new, across the room");
        assertTrue(FaceIndex.startsEntry(false, 90, 0.95f, 0.3), "a clear face");
        assertFalse(FaceIndex.startsEntry(false, 50, 0.8f, 0.3), "nearly someone known: probably them");
        assertTrue(FaceIndex.startsEntry(true, 50, 0.8f, 0.3), "but kept when someone asked who is here");
        assertFalse(FaceIndex.startsEntry(true, 30, 0.95f, 0), "too small to know again");
        var sam = new FaceIndex.Seen(1, "Sam", 1, "on the left", 90, true, null);
        var who = new FaceIndex.Seen(2, null, 0, "on the right", 90, false, null);
        assertEquals("", FaceIndex.group(List.of(who), 0), "one person: ask away");
        assertEquals("", FaceIndex.group(List.of(sam, sam), 0));
        assertTrue(FaceIndex.group(List.of(sam, who), 0).contains("Don't ask"));
        assertTrue(FaceIndex.group(List.of(sam), 1).contains("Don't ask"));
        assertTrue(FaceIndex.describe(List.of(new FaceIndex.Seen(null, null, 0, "in the middle", 30, false, null))).contains("come closer"));

        assumeTrue(PHOTOS != null && Files.exists(MODELS.resolve("face_recognition_sface_2021dec.onnx")), "no models or photos here");
        Path faces = Files.createDirectories(dir.resolve("faces"));
        for (String m : List.of("face_detection_yunet_2023mar.onnx", "face_recognition_sface_2021dec.onnx"))
            Files.copy(MODELS.resolve(m), faces.resolve(m));
        FaceIndex idx = new FaceIndex(dir.toString());
        assertTrue(idx.ready());
        // Across the room: Lena, scaled until her face is about 50 px.
        byte[] lena = Files.readAllBytes(Path.of(PHOTOS, "lena.jpg"));
        var big = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(lena));
        double k = 50.0 / idx.peek(lena).get(0).px();
        var small = new java.awt.image.BufferedImage((int) (big.getWidth() * k), (int) (big.getHeight() * k), java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = small.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(big, 0, 0, small.getWidth(), small.getHeight(), null);
        g.dispose();
        var bo = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(small, "jpeg", bo);
        byte[] far = bo.toByteArray();
        int px = idx.peek(far).get(0).px();
        assertTrue(px >= 40 && px < 64, "her face is " + px + " px");

        assertTrue(idx.catalog().isEmpty(), "only looking");
        var seen = idx.identify(far, "Desk");
        assertEquals("People you see: someone you don't know.", FaceIndex.describe(seen));
        assertEquals(1, idx.catalog().size(), "on the People page, to be named");
        assertTrue(idx.thumbnail(seen.get(0).id()).isPresent());
        assertEquals(seen.get(0).id(), idx.identifyAsked(far, "Desk").get(0).id(), "once, not every time");

        // Seen only by another camera: kept as well, and the last look is still the picture shown.
        idx.remove(seen.get(0).id());
        assertTrue(idx.identifyAsked(RoomLookTest.jpeg(java.awt.Color.GRAY, 640), "Desk").isEmpty());
        assertEquals(1, idx.alsoSeen(lena, "Shelf").size());
        assertEquals(1, idx.catalog().size());
        assertEquals("Look first, then say who it is.", idx.remember("Lena", null), "nobody was in the picture shown");
    }

    @Test
    void picturesAddedByHandAreMatchedFirst(@TempDir Path dir) throws Exception {
        assumeTrue(PHOTOS != null && Files.exists(MODELS.resolve("face_recognition_sface_2021dec.onnx")), "no models or photos here");
        Path faces = Files.createDirectories(dir.resolve("faces"));
        for (String m : List.of("face_detection_yunet_2023mar.onnx", "face_recognition_sface_2021dec.onnx"))
            Files.copy(MODELS.resolve(m), faces.resolve(m));
        FaceIndex idx = new FaceIndex(dir.toString());
        byte[] lena = Files.readAllBytes(Path.of(PHOTOS, "lena.jpg"));

        FaceIndex.Added a = idx.enroll(lena, null, "test");
        assertTrue(a.ask(), "nobody matches: asks who it is: " + a);
        assertTrue(idx.catalog().isEmpty(), "nothing kept until it's named");
        assertEquals("Added Lena to the catalog.", idx.enroll(lena, "Lena", "test").said());
        FaceIndex.Added again = idx.enroll(lena, null, "test");
        assertEquals("Lena", again.name());
        assertFalse(again.added(), "the same picture adds nothing");
        assertTrue(again.said().contains("already in the catalog"), again.said());
        assertTrue(idx.enroll(lena, "Ana", "test").said().startsWith("That looks like Lena, not Ana"));
        assertEquals(1, idx.catalog().size());
    }

    @Test
    void twoPeopleInOnePictureAreNamedApart(@TempDir Path dir) throws Exception {
        assumeTrue(PHOTOS != null && Files.exists(MODELS.resolve("face_recognition_sface_2021dec.onnx")), "no models or photos here");
        nu.pattern.OpenCV.loadLocally();
        Path faces = Files.createDirectories(dir.resolve("faces"));
        for (String m : List.of("face_detection_yunet_2023mar.onnx", "face_recognition_sface_2021dec.onnx"))
            Files.copy(MODELS.resolve(m), faces.resolve(m));
        FaceIndex idx = new FaceIndex(dir.toString());
        assertTrue(idx.ready());
        // Two people side by side: lena.jpg on the left, a mirrored, darker lena.jpg on the right
        // stands in for a second face (the catalog keeps both, as different entries or one).
        org.opencv.core.Mat lena = org.opencv.imgcodecs.Imgcodecs.imread(Path.of(PHOTOS, "lena.jpg").toString());
        org.opencv.core.Mat messi = org.opencv.imgcodecs.Imgcodecs.imread(Path.of(PHOTOS, "messi5.jpg").toString());
        org.opencv.core.Mat right = new org.opencv.core.Mat();
        org.opencv.imgproc.Imgproc.resize(messi, right, new org.opencv.core.Size(messi.cols() * (double) lena.rows() / messi.rows(), lena.rows()));
        org.opencv.core.Mat both = new org.opencv.core.Mat();
        org.opencv.core.Core.hconcat(List.of(lena, right), both);
        org.opencv.core.MatOfByte jpg = new org.opencv.core.MatOfByte();
        org.opencv.imgcodecs.Imgcodecs.imencode(".jpg", both, jpg);
        byte[] pic = jpg.toArray();

        List<FaceIndex.Seen> seen = idx.identify(pic);
        assumeTrue(seen.size() >= 2, "both faces found: " + seen);
        // Neither has a name: it asks which one, even when one was too small to keep on its own.
        assertTrue(idx.remember("Lena", null).startsWith("There are several people there"));
        assertEquals("Got it: that's Lena.", idx.remember("Lena", "the one on the left"));
        // Now only one is unnamed: that's the one meant, kept even if it was small.
        idx.identify(pic);
        String said = idx.remember("Leo", null);
        assertTrue(said.equals("Got it: that's Leo.") || said.startsWith("Their face was too small"), said);
        String desc = FaceIndex.describe(idx.identify(pic));
        assertTrue(desc.contains("Lena (on the left)"), desc);
        if (said.startsWith("Got it")) assertTrue(desc.contains("Leo"), desc);
        assertEquals("Say where they are: left, middle or right.", idx.remember("Lena", "over there"));
    }
}
