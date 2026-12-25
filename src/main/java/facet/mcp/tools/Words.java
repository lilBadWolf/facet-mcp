package facet.mcp.tools;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Simple keyword matching shared by memory and notes search. */
final class Words {

    private static final Set<String> STOP = Set.of("the", "and", "for", "you", "your", "are", "was", "what",
            "who", "whats", "with", "that", "this", "have", "has", "had", "about", "from", "they", "them", "their",
            "user", "users", "does", "did", "can", "any", "all", "how", "when", "where", "which", "there", "tell",
            "know", "remember", "note", "notes", "my", "me", "is", "of", "to", "in", "on", "a", "an", "do", "i");

    private Words() {}

    /** Lower-case word stems without stop words. */
    static Set<String> stems(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) return out;
        for (String w : text.toLowerCase(Locale.ROOT).split("[^a-z0-9']+")) {
            w = w.replace("'", "");
            if (w.length() < 2 || STOP.contains(w)) continue;
            out.add(stem(w));
        }
        return out;
    }

    static String stem(String w) {
        if (w.length() > 5 && w.endsWith("ing")) return w.substring(0, w.length() - 3);
        if (w.length() > 4 && w.endsWith("ies")) return w.substring(0, w.length() - 3) + "y";
        if (w.length() > 4 && w.endsWith("es")) return w.substring(0, w.length() - 2);
        if (w.length() > 3 && w.endsWith("s") && !w.endsWith("ss")) return w.substring(0, w.length() - 1);
        if (w.length() > 4 && w.endsWith("ed")) return w.substring(0, w.length() - 2);
        return w;
    }

    /** How many query stems the text contains. */
    static int score(Set<String> query, String text) {
        Set<String> t = stems(text);
        int n = 0;
        for (String q : query) if (t.contains(q)) n++;
        return n;
    }
}
