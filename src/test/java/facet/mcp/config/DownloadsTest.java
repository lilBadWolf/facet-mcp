package facet.mcp.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class DownloadsTest {

    @TempDir
    Path dir;
    HttpServer web;
    String at;
    final AtomicInteger asked = new AtomicInteger();

    @BeforeEach
    void serve() throws Exception {
        var zip = new ByteArrayOutputStream();
        try (var z = new ZipOutputStream(zip)) {
            z.putNextEntry(new ZipEntry("other.txt"));
            z.write("no".getBytes());
            z.putNextEntry(new ZipEntry("towns.txt"));
            z.write("towns".getBytes());
        }
        web = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        web.createContext("/", x -> {
            asked.incrementAndGet();
            byte[] b = x.getRequestURI().getPath().equals("/z.zip") ? zip.toByteArray() : "model".getBytes();
            x.sendResponseHeaders(x.getRequestURI().getPath().equals("/gone") ? 404 : 200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        web.start();
        at = "http://127.0.0.1:" + web.getAddress().getPort();
    }

    @AfterEach
    void stop() { web.stop(0); }

    @Test
    void fetchesWhatsMissingOnce() throws Exception {
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("model".getBytes()));
        var items = List.of(new Downloads.Item("faces/m.onnx", at + "/m", sha, null),
                new Downloads.Item("geo/towns.txt", at + "/z.zip", null, "towns.txt"));
        var d = new Downloads(dir.toString(), true);
        d.fetchMissing(items);
        assertEquals("model", Files.readString(dir.resolve("faces/m.onnx")));
        assertEquals("towns", Files.readString(dir.resolve("geo/towns.txt")));
        d.fetchMissing(items);
        assertEquals(2, asked.get(), "what's there isn't fetched again");
    }

    @Test
    void aWrongOrMissingFileIsNotKept() throws Exception {
        new Downloads(dir.toString(), true).fetchMissing(List.of(
                new Downloads.Item("a/wrong", at + "/m", "00", null),
                new Downloads.Item("a/gone", at + "/gone", null, null),
                new Downloads.Item("a/empty.txt", at + "/z.zip", null, "nope.txt"),
                new Downloads.Item("a/fine", at + "/m", null, null)));
        try (var left = Files.list(dir.resolve("a"))) {
            assertEquals(List.of("fine"), left.map(p -> p.getFileName().toString()).toList());
        }
    }
}
