# facet-mcp

The tool server for [Facet](https://github.com/lilBadWolf/facet): what lets the personas see a room, know
who's in it, remember things and look things up. One small Java server on your own network, for
every Facet in the house. No accounts, and no keys needed to start.

Facet works without it. With it, personas can answer things like *"what am I holding?"*, *"who's
home?"*, *"remind me at six"*, *"where did I leave my keys?"* and *"will it rain?"*.

## Install

**Raspberry Pi (64-bit) or a Debian or Ubuntu machine:**

Download `facet-mcp-<version>.tar.gz` from the [latest release](https://github.com/lilBadWolf/facet-mcp/releases/latest), then:

```sh
tar -xzf facet-mcp-*.tar.gz
cd facet-mcp-*/
./install.sh
```

It installs Java if it's missing, starts the server as a service on port 8282 (and at every boot),
makes its keys, and fetches the face models. `./install.sh --help` has the options. To update, do the
same with the newer release. From a copy of this repository it's the same script: it builds the
server first.

**Docker (Linux):**

```sh
docker compose up -d --build
```

**Anywhere else with Java 21:** `./mvnw package`, then `java -jar target/facet-mcp.jar`.

Then in Facet: **Settings → Tool servers**, and add `http://<that machine>.local:8282/voice/sse`.

To see whether everything works, open `http://<that machine>.local:8282/`: the dashboard. It and
Facet's People page ask for the admin key, which is in `~/.config/facet-mcp/admin-key` (in Docker:
`docker compose exec facet-mcp cat /config/admin-key`).

## What it does

| | Tools |
|---|---|
| **Facets** | `facets_list`, `facet_tell`: find each other on the network, pass messages between rooms |
| **Cameras** | `camera_list`, `camera_look`, `camera_register`, `camera_forget` |
| **EyeBots with sound** | `eyebot_use` (a Facet listens and speaks through one), `eyebot_say`, `eyebot_music` |
| **People** | `face_remember`, `face_list`, `face_forget`, `people_where`: who's here, by face, and by voice with `--voices` |
| **Rooms** | `describe_room`, `find_object`: what the rooms look like, from cameras you switch on for it, and where the things you named on a lidar's map are (a piFacet with one) |
| **Sensors** | `room_sensors`, `room_climate` |
| **Kept for you** | `memory_remember`, `memory_recall`, `memory_forget`, `reminder_set`, `reminder_list`, `reminder_cancel`, `note_save`, `note_read`, `note_search`, `note_list`, `note_delete` |
| **Lookups** | `get_weather`, `news_headlines`, `sports_scores`, `web_search`, `read_article`, `wikipedia_lookup`, `define_word`, `calculate`, `convert_units`, `currency_convert`, `get_current_datetime`, `convert_timezone`, `date_difference`, `system_status` |
| **Once set up** | Home Assistant's own tools, `plex_recently_added`, `plex_on_deck` |

It also serves Facet's pages: the People catalog, check-ins and greetings, Integrations, and
pictures sized for the boards.

## Dashboard

At `http://<that machine>.local:8282/`: what's working, what isn't and what to do about it, which
Facets are on, how much is kept, which tools get used, how fast they are and the latest calls. It
needs the admin key, as the latest calls show what was asked. The key stays in that browser until
you choose *Forget the key*.

Its other tabs hold what it keeps, to look through and change: **People** (names, pictures, voices),
**Memories** (what every Facet knows, and each character's own), **Notes**, **Reminders** and
**Rooms** (which cameras it remembers rooms from).

## Backup

Once a day it puts a copy of the database and your notes in `~/.local/share/facet-mcp/backups` (in
Docker, `/data/backups`) and keeps the newest seven. *Back up now* on the dashboard makes one right away. They're on the same
disk, so for a disk that dies, set `mcp.backup.dir` to another one. They hold people's pictures and
the Home Assistant token: keep them private. Your keys and settings (`~/.config/facet-mcp`) aren't in
them.

To go back to one:

```sh
systemctl --user stop facet-mcp
cd ~/.local/share/facet-mcp
mkdir -p before && mv facet.db* before/
unzip -o backups/facet-<date>.zip
systemctl --user start facet-mcp
```

## Music on two servers

With two servers that share (`mcp.sync.peers`), either can keep a copy of the other's songs, to play them
when it's away: *Keep a copy of the music here* on its dashboard. It's off until you switch it on, uses
at most 5 GB unless you change that, and follows the other server's folder: new songs come, removed ones
go. The other server's files are never changed. Switching it off removes the copies.

## Settings

Yours go in `~/.config/facet-mcp/application.yml` (the installer puts [an example](config/application.example.yml)
there); the built-in ones, with what each does, are in [application.yml](src/main/resources/application.yml).
Restart after a change: `systemctl --user restart facet-mcp`.

| To have | Set |
|---|---|
| Memory that finds facts by meaning | `mcp.memory.embed-url`, `embed-model` |
| Room memory (`describe_room`, `find_object`) | `mcp.rooms.vision-url`, `vision-model`, then switch cameras on for it in Facet |
| Home Assistant | Facet's Integrations page |
| Plex | its token in `~/.config/facet-mcp/plex-token`, then restart |
| GIFs | a Giphy key in `~/.config/facet-mcp/giphy-key` |
| Music a Facet can play | `mcp.music.dir`, a folder of songs (`mcp.music.folders` for only some folders in it) |
| Two servers sharing people, memories and reminders | `mcp.sync.peers` on both, and the same `sync-key` file |

## Endpoints

| | For | Shows |
|---|---|---|
| `/voice/sse`, `/voice/mcp` | Facet | a short list, results cleaned up for speech |
| `/sse`, `/mcp` | other MCP clients | everything but Home Assistant's admin tools |
| `/admin/sse`, `/admin/mcp` | you | everything; needs the admin key |

## Privacy

- Keep it on your home network. The first two endpoints have no login: anyone on the network can
  use those tools. Don't forward its port to the internet.
- Everything it keeps is in `~/.local/share/facet-mcp`: memories, reminders, and for each person the
  small cropped face pictures (and voice clips) they're known by. No whole pictures are kept.
- The People pages, the dashboard and `/stats` need the admin key. Deleting somebody there deletes their pictures and clips.
- Each character also has memories of its own: a diary its Facet writes after a conversation
  (`POST /diary`, open to the home network like the other calls Facets make), and what it was told in
  confidence. Only that character recalls them; you see them all on the People page.
- Room memory keeps words, not pictures, and no camera is used for it until you switch it on.
- Lookups go to the services listed in [THIRD-PARTY.md](THIRD-PARTY.md).

## Working on it

```sh
./mvnw test                   # needs no network and no hardware
./mvnw package                # target/facet-mcp.jar
```

The face tests run when the models are there and `FACE_TEST_DIR` has OpenCV's sample pictures
`lena.jpg` and `messi5.jpg` (from its `samples/data`); `FACE_MODELS_DIR` if the models are elsewhere.

A new tool is a `@Service` with `@Tool` methods in `tools/`, added to `McpServerConfig`, and named in
the voice endpoint's list in `application.yml` if the Facets should have it.

**A release:** put the new version in `pom.xml` and `RELEASE.md`, push, then push a tag with it
(`git tag v<version> && git push origin v<version>`). GitHub tests it, builds it and publishes it. An
ordinary push only runs the tests.

## License

[Unlicense](LICENSE) for our part. It started from Mustafa Behrainwala's mcpServer, whose parts stay
under their own terms: see [THIRD-PARTY.md](THIRD-PARTY.md).
