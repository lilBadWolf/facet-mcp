package facet.mcp.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Embeddings from an OpenAI-compatible /v1/embeddings endpoint (e.g. qwen3-embed).
 * Config: mcp.memory.embed-url (the server's /v1 base; empty = off) and mcp.memory.embed-model.
 */
@Service
public class OpenAiEmbedder implements Embedder {

    private static final Logger log = LoggerFactory.getLogger(OpenAiEmbedder.class);

    private final String url;
    private final String model;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json = new ObjectMapper();

    public OpenAiEmbedder(@Value("${mcp.memory.embed-url:}") String url,
                          @Value("${mcp.memory.embed-model:qwen3-embed}") String model) {
        this.url = url == null ? "" : url.strip().replaceAll("/+$", "");
        this.model = model;
    }

    @Override
    public float[][] embed(List<String> texts) {
        if (url.isEmpty() || texts.isEmpty()) return null;
        try {
            String body = json.writeValueAsString(Map.of("model", model, "input", texts));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url + "/embeddings"))
                    .timeout(Duration.ofSeconds(20))          // a cold model takes a second or two to load
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                log.warn("Embeddings: HTTP {} {}", r.statusCode(), r.body().length() > 200 ? r.body().substring(0, 200) : r.body());
                return null;
            }
            JsonNode data = json.readTree(r.body()).path("data");
            float[][] out = new float[texts.size()][];
            for (JsonNode d : data) {
                JsonNode e = d.path("embedding");
                float[] v = new float[e.size()];
                for (int i = 0; i < v.length; i++) v[i] = (float) e.get(i).asDouble();
                out[d.path("index").asInt(0)] = v;
            }
            for (float[] v : out) if (v == null) return null;
            return out;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Embeddings unavailable: {}", e.toString());
            return null;
        }
    }
}
