package facet.mcp.tools;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Facets in one room hearing when another talks, and what it said. */
class FacetRoomTest {

    private final FacetNetwork net = new FacetNetwork(false);
    private final AppLink link = new AppLink();
    private final FacetTool tool = new FacetTool(null, net, link, new PeopleBoard());

    private void on(String client, String name, String room, boolean asleep) {
        tool.claim(client, name.toLowerCase(), name, room, asleep);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> heard(String client) throws Exception {
        return (List<Map<String, Object>>) link.await(client).get(1, TimeUnit.SECONDS).get("room");
    }

    @Test
    void onlyTheOthersAwakeInTheRoomHear() throws Exception {
        on("Pi", "Viktor", "Office", false);
        on("Desk", "Ada", "the office", false);
        on("Tablet", "House", "Kitchen", false);
        on("Old", "Marilyn", "Office", true);
        on("Nowhere", "Jane", "", false);
        var waiting = link.await("Desk");
        assertThat(tool.room("Pi", "Office", Map.of("state", "speaking", "name", "Viktor", "text", "Hello."))).isEqualTo(1);
        assertThat(waiting.get(1, TimeUnit.SECONDS).toString()).contains("speaking").contains("Hello.");
        assertThat(link.await("Pi").isDone()).isFalse();
        assertThat(link.await("Tablet").isDone()).isFalse();
        assertThat(tool.room("Nowhere", "", Map.of("state", "speaking"))).isZero();
    }

    @Test
    void whatHappensBetweenTwoWaitsComesInOrder() throws Exception {
        on("Pi", "Viktor", "Office", false);
        on("Desk", "Ada", "Office", false);
        tool.room("Pi", "Office", Map.of("state", "speaking", "text", "One."));
        tool.room("Pi", "Office", Map.of("state", "idle", "text", "One. Two.", "to", "Desk", "turn", 1, "turns", 4, "junk", "x", "music", true));
        var got = heard("Desk");
        assertThat(got).extracting(e -> e.get("state")).containsExactly("speaking", "idle");
        assertThat(got.get(1)).containsEntry("turn", 1).containsEntry("to", "Desk").containsEntry("music", true).doesNotContainKey("junk");
        assertThat(link.await("Desk").isDone()).isFalse();
    }

    @Test
    void smallTalkReachesTheOneItIsForInAnotherRoomOrNone() throws Exception {
        on("Roamer", "Minnie", "", false);
        on("Desk", "Ada", "Office", false);
        on("Tablet", "House", "Kitchen", false);
        assertThat(tool.room("Roamer", "", Map.of("state", "speaking", "text", "Hello, Ada.", "to", "desk", "chat", "1", "turn", 1, "turns", 2))).isEqualTo(1);
        assertThat(heard("Desk").get(0)).containsEntry("text", "Hello, Ada.");
        assertThat(link.await("Tablet").isDone()).isFalse();
        assertThat(tool.room("Roamer", "", Map.of("state", "speaking", "to", "Roamer"))).isZero();
        assertThat(tool.room("Roamer", "", Map.of("state", "speaking", "to", "Nobody"))).isZero();
    }

    @Test
    void longWordsAreCut() throws Exception {
        on("Pi", "Viktor", "Office", false);
        on("Desk", "Ada", "Office", false);
        tool.room("Pi", "Office", Map.of("state", "idle", "text", "x".repeat(9000)));
        assertThat((String) heard("Desk").get(0).get("text")).hasSize(1500);
    }

    @Test
    void theCheckInSaysWhoIsBesideIt() {
        on("Pi", "Viktor", "Office", false);
        on("Tablet", "House", "Kitchen", false);
        assertThat(tool.claim("Desk", "ada", "Ada", "Office", false).get("mates")).isEqualTo(List.of(Map.of("client", "Pi", "name", "Viktor")));
    }

    /** A board whose firmware knows about rooms: it hears in order, and what it says goes to its announced room. */
    @Test
    void aBoardHearsAndIsHeard() throws Exception {
        BlockingQueue<String> got = new LinkedBlockingQueue<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/room", ex -> {
            got.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            net.add(new FacetNetwork.Device("Board", "127.0.0.1", port, "face", "Office", "house", "Mr. House", List.of("speak", "room"), "", ""));
            net.add(new FacetNetwork.Device("Old board", "127.0.0.1", port, "face", "Office", "yesman", "Yes Man", List.of("speak"), "", ""));
            on("Pi", "Viktor", "Office", false);
            for (int i = 1; i <= 5; i++) assertThat(tool.room("Pi", "Office", Map.of("state", "speaking", "text", "Line " + i))).isEqualTo(1);
            for (int i = 1; i <= 5; i++) assertThat(got.poll(3, TimeUnit.SECONDS)).contains("Line " + i).contains("\"client\":\"Pi\"");
            assertThat(tool.room("Board", null, Map.of("state", "speaking", "text", "From the board."))).isEqualTo(1);
            assertThat(heard("Pi").get(0)).containsEntry("text", "From the board.").containsEntry("client", "Board");
            assertThat(tool.claim("Board", null, null, null, false).get("mates")).isEqualTo(List.of(Map.of("client", "Pi", "name", "Viktor")));
        } finally {
            server.stop(0);
        }
    }
}
