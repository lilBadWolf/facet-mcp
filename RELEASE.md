The first release of facet-mcp, the tool server for [Facet](https://github.com/lilBadWolf/facet). It lets
the personas see a room, know who's in it, remember things and look things up, all from one machine
on your own network.

**To install** on a 64-bit Raspberry Pi, or a Debian or Ubuntu machine, download
`facet-mcp-0.1.0.tar.gz` below and run:

```sh
tar -xzf facet-mcp-0.1.0.tar.gz
cd facet-mcp-0.1.0
./install.sh
```

Then add `http://<that machine>.local:8282/voice/sse` in Facet, under Settings, Tool servers.

What's in it:

- **People**, by face and (with `--voices`) by voice. Something that isn't a face can be marked as one
  to ignore.
- **Memory**: about each person, and each character's own. You can read, change, pin and delete all of
  it on Facet's People page.
- **Rooms, cameras and sensors**: what a camera sees, where you left something, how warm it is.
- **Facets that know about each other**: who's on, who's talking, and messages between rooms.
- **Reminders, notes, music, weather, news, scores, lookups**, and Home Assistant's tools once it's connected.
- **A dashboard** at `http://<that machine>.local:8282/`: what's working, what isn't and how to fix it.
- **A daily backup** of everything it keeps.

Keep it on your home network: Facets talk to it without a login, so don't open its port to the internet.
