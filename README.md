# Claude Bridge

Lader Claude styre din egen Minecraft-klient gennem LabyMod 4 og forbinder den igen, når en server genstarter.

    Minecraft + addon (din pc)  --TLS, udgående-->  bridge.py (t3-maskinen)  <--unix-socket--  mcp_server.py  <--  Claude

- `claude-bridge.jar`: addonet, klar til brug. Den indeholder din adgang til bridgen, så del den ikke. Den er ikke i git.
- `addon/`: kildekoden. `bridge/`: bridge, MCP-server og opsætning.
- `~/.config/labymod-mcp/`: certifikat, nøgle og token.

## Sæt op fra et tomt repo

    python3 bridge/setup.py <maskinens offentlige ip>     # laver nøgler, kræver openssl
    cp bridge/labymod-bridge.service ~/.config/systemd/user/
    systemctl --user enable --now labymod-bridge

Repoet skal ligge i `~/labymod-mcp`, ellers skal stien i service-filen rettes. Byg derefter jar'en som beskrevet nedenfor, og tilføj
`python3 -I ~/labymod-mcp/bridge/mcp_server.py` som MCP-server (stdio).

## Installér

Læg `claude-bridge.jar` i `%APPDATA%\.minecraft\labymod-neo\addons`, og genstart Minecraft.

## Byg igen

    JAVA_HOME=$(ls -d ~/.local/share/jdks/jdk-25*) ./gradlew build createReleaseJar   # i addon/
    cp build/libs/claudebridge-release.jar ../claude-bridge.jar

Ny IP eller port: `python3 bridge/setup.py <ip> [port]`, byg igen, og genstart servicen.
Nyt token: slet `~/.config/labymod-mcp/config.json` først.

## Drift

    systemctl --user status labymod-bridge
    journalctl --user -u labymod-bridge
    python3 bridge/mcp_server.py call status      # alle værktøjer kan kaldes sådan

## Grænser

- Venstreklik (slag og gravning) uden vinduet i fokus er kun lavet til 1.8.9. Det samme gælder slag på mobs og spillere.
- `walk_to` går lige ud og finder ikke vej.
- Der forbindes ikke igen efter ban, whitelist, login et andet sted, eller når man selv forlader serveren.
