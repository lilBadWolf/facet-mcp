facet-mcp is the tool server for [Facet](https://github.com/lilBadWolf/facet). It lets the personas see a
room, know who's in it, remember things, play music and look things up, all from one machine on your own
network.

**New in 0.1.3: Facets know what's going on in the room**

Most of this goes with [Facet 0.1.13](https://github.com/lilBadWolf/facet/releases/tag/app-v0.1.13) and a piFacet with a lidar and a camera.

- Ask a Facet where something is and it can use the piFacet's map of the room: the things you named, and, said as guesses, the things its camera recognized. It also knows if a door is open.
- Ask who's around and it can say more than the room, like "sitting in the office chair". It's read fresh every time and never written down.
- The piFacet can check who's in a picture without the picture or the face being kept.
- Facets that move around can greet each other when they meet, whatever room they're in.

**To install** on a 64-bit Raspberry Pi, or a Debian or Ubuntu machine, download
`facet-mcp-0.1.3.tar.gz` below and run:

```sh
tar -xzf facet-mcp-0.1.3.tar.gz
cd facet-mcp-0.1.3
./install.sh
```

**To update**, do the same: your settings and everything it keeps stay.

In Facet, add `http://<that machine>.local:8282/voice/sse` under Settings, Tool servers. The dashboard is at
`http://<that machine>.local:8282/`.

Keep it on your home network: Facets talk to it without a login, so don't open its port to the internet.
