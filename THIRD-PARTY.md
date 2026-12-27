# Other people's work in here

## mcpServer, by Mustafa Behrainwala

facet-mcp started from [mbahrainwala/mcpServer](https://github.com/mbahrainwala/mcpServer), a
general-purpose MCP server with many more tools (science, finance, Excel, SQL, coding helpers…).
It can run beside this one if you want those: Facet takes several tool servers.

Its README gives its license as MIT. These files come from it, with our changes:

- `tools/`: `DateTimeTool`, `DictionaryTool`, `MathTool`, `UnitConverterTool`, `WebSearchTool`, `WikipediaTool`
- `service/WebSearchService`, `model/SearchResult`, `config/McpProperties`, `FacetMcpApplication`
- the tests of those, and the start of `config/McpServerConfig`, `application.yml`, `pom.xml` and `Dockerfile`

> Copyright (c) Mustafa Behrainwala
>
> Permission is hereby granted, free of charge, to any person obtaining a copy of this software and
> associated documentation files (the "Software"), to deal in the Software without restriction,
> including without limitation the rights to use, copy, modify, merge, publish, distribute,
> sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is
> furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all copies or
> substantial portions of the Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
> NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
> NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
> DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT
> OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## Libraries inside the built server

`facet-mcp.jar` carries these as they were published, each with its own license and notices inside it;
`pom.xml` names the versions.

- [Spring](https://spring.io/) (Boot, Framework, AI), Tomcat, Jackson, Micrometer, Reactor, SnakeYAML and
  [JmDNS](https://github.com/jmdns/jmdns): Apache License 2.0
- [OpenCV](https://opencv.org/), as packed by [openpnp](https://github.com/openpnp/opencv): Apache License 2.0
- [sqlite-jdbc](https://github.com/xerial/sqlite-jdbc): Apache License 2.0, with SQLite, which is public domain
- [MCP Java SDK](https://github.com/modelcontextprotocol/java-sdk), [jsoup](https://jsoup.org/), SLF4J and JTokkit: MIT
- [TwelveMonkeys ImageIO](https://github.com/haraldk/TwelveMonkeys) and ANTLR: BSD 3-Clause
- [Logback](https://logback.qos.ch/): EPL 1.0 or LGPL 2.1

## Downloaded when it first runs (not in this repository)

- **YuNet** (finds faces) and **SFace** (tells them apart), from [OpenCV's model zoo](https://github.com/opencv/opencv_zoo),
  each under the license in its folder there.
- **GeoNames**' list of towns, [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), from [geonames.org](https://www.geonames.org/).
- With `--voices`: [SpeechBrain](https://speechbrain.github.io/)'s ECAPA speaker model, from Hugging Face.

## Services it asks

Weather from [Open-Meteo](https://open-meteo.com/), exchange rates from [Frankfurter](https://frankfurter.dev/) and
ExchangeRate-API, news from Google News, scores from ESPN, words from [dictionaryapi.dev](https://dictionaryapi.dev/),
search from DuckDuckGo, facts and pictures from Wikipedia, place names from OpenStreetMap's Nominatim
(only without the town list), and GIFs from Giphy (only with your key).
