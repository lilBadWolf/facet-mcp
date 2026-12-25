package facet.mcp.tools;

import java.util.List;

/** Turns texts into vectors, so memory can be searched by meaning. */
public interface Embedder {

    /** One vector per text, in order; null when no embedding model is set or it can't be reached. */
    float[][] embed(List<String> texts);

    /** Cosine similarity of two vectors of the same length. */
    static double cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
        return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
    }
}
