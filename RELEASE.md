facet-mcp is the tool server for [Facet](https://github.com/lilBadWolf/facet). It lets the personas see a
room, know who's in it, remember things, play music and look things up, all from one machine on your own
network.

**New in 0.1.2: a dashboard for what it remembers, and EyeBots that speak**

- The dashboard has tabs for people, memories, notes, reminders and rooms, to look through and change what's
  kept. They need the admin key.
- `eyebot_use`, `eyebot_say` and `eyebot_music`: a Facet can listen and speak through an EyeBot that has a
  speaker and microphones, make announcements there and play music.
- It works out which room a Facet that moves around is in, from the devices it hears over Bluetooth.
- The EyeBot and Bluetooth parts need Facet 0.1.11 or later.

**To install** on a 64-bit Raspberry Pi, or a Debian or Ubuntu machine, download
`facet-mcp-0.1.2.tar.gz` below and run:

```sh
tar -xzf facet-mcp-0.1.2.tar.gz
cd facet-mcp-0.1.2
./install.sh
```

**To update**, do the same: your settings and everything it keeps stay.

In Facet, add `http://<that machine>.local:8282/voice/sse` under Settings, Tool servers. The dashboard is at
`http://<that machine>.local:8282/`.

Keep it on your home network: Facets talk to it without a login, so don't open its port to the internet.
