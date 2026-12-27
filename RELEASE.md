facet-mcp is the tool server for [Facet](https://github.com/lilBadWolf/facet). It lets the personas see a
room, know who's in it, remember things, play music and look things up, all from one machine on your own
network.

**New in 0.1.1: music when the other server is away**

- With two servers that share, one can keep a copy of the other's songs and play them when it's off or
  can't be reached. Switch on *Keep a copy of the music here* on its dashboard.
- It's off until you switch it on, and uses at most 5 GB unless you change that. New songs are copied,
  removed ones go, and the other server's files are never changed.
- The server with the songs needs 0.1.1 too. For a song that's playing to carry on without a break, use
  Facet 0.1.10 or later.

**To install** on a 64-bit Raspberry Pi, or a Debian or Ubuntu machine, download
`facet-mcp-0.1.1.tar.gz` below and run:

```sh
tar -xzf facet-mcp-0.1.1.tar.gz
cd facet-mcp-0.1.1
./install.sh
```

**To update**, do the same: your settings and everything it keeps stay.

In Facet, add `http://<that machine>.local:8282/voice/sse` under Settings, Tool servers. The dashboard is at
`http://<that machine>.local:8282/`.

Keep it on your home network: Facets talk to it without a login, so don't open its port to the internet.
