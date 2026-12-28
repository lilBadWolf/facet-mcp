package facet.mcp.config;

import facet.mcp.tools.*;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * The tools this server offers. ToolHub puts them on the endpoints, each showing what its
 * include/exclude lists allow (mcp.hub.profiles). A new tool: a @Service with @Tool methods,
 * added here, and its name in the voice endpoint's list if the Facets should have it.
 */
@Configuration
public class McpServerConfig {

    @Bean
    public ToolCallbackProvider allToolsProvider(
            // The house: Facets, cameras, sensors, people
            FacetTool facets, CameraTool cameras, EyeBotTool eyebots, RoomMemory rooms, ClimateTool climate, SensorsTool sensors,
            FaceIndex faces, PeopleBoard people,
            // What it keeps for you
            MemoryTool memory, NotesTool notes, ReminderTool reminders,
            // Everyday lookups
            WeatherTool weather, NewsTool news, SportsTool sports, WebSearchTool search, ReadArticleTool articles,
            WikipediaTool wikipedia, DictionaryTool dictionary, MathTool math, UnitConverterTool units,
            CurrencyTool currency, DateTimeTool dateTime, SystemStatusTool status,
            // Only once it's set up
            PlexTool plex) {

        List<Object> tools = new ArrayList<>(List.of(facets, cameras, eyebots, rooms, climate, sensors, faces, people,
                memory, notes, reminders,
                weather, news, sports, search, articles, wikipedia, dictionary, math, units, currency, dateTime, status));
        if (plex.configured()) tools.add(plex);
        return MethodToolCallbackProvider.builder().toolObjects(tools.toArray()).build();
    }
}
