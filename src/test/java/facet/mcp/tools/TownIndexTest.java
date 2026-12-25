package facet.mcp.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TownIndexTest {

    private static String row(String name, double lat, double lon, String cc, String a1) {
        return row(name, lat, lon, cc, a1, "PPL");
    }

    private static String row(String name, double lat, double lon, String cc, String a1, String code) {
        // geonameid, name, asciiname, alternatenames, lat, lon, class, code, cc, cc2, admin1, ...
        return String.join("\t", "1", name, name, "", String.valueOf(lat), String.valueOf(lon), "P", code, cc, "", a1,
                "", "", "", "1000", "", "0", "Zone", "2020-01-01");
    }

    @Test
    void theNearestTownWithItsRegion(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("cities1000.txt"), String.join("\n",
                row("Springfield", 39.80, -89.64, "US", "IL"),
                row("Chatham", 39.67, -89.70, "US", "IL"),
                row("Lyon", 45.75, 4.85, "FR", "84"),
                row("Lyon 03", 45.76, 4.84, "FR", "84", "PPLX")) + "\n");
        Files.writeString(dir.resolve("admin1CodesASCII.txt"), "FR.84\tAuvergne-Rhône-Alpes\tAuvergne-Rhone-Alpes\t11071625\n");
        TownIndex t = new TownIndex(dir);
        assertEquals("Springfield, IL", t.near(39.78, -89.65));
        assertEquals("Chatham, IL", t.near(39.68, -89.71));
        assertEquals("Lyon, Auvergne-Rhone-Alpes", t.near(45.76, 4.84));
        assertEquals("", t.near(0, 0), "nothing within 30 km");
    }

    @Test
    void withoutTheListItSaysSo(@TempDir Path dir) {
        assertNull(new TownIndex(dir).near(39.8, -89.6));
    }
}
