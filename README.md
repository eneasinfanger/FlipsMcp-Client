# minecraft-control

Lets an MCP client (e.g. Claude Code) drive a running Minecraft client: key and mouse
input, looking around, hotbar/inventory clicks, chat/commands, state and screenshots.
**Dev tool only** – never ship it with a released mod.

```
Claude Code ──stdio──▶ bridge (TypeScript, MCP) ──HTTP 127.0.0.1:25580──▶ mod (Fabric, in the game)
```

Target: Minecraft 26.1.2, Fabric, Java 25.

## Run

```sh
# 1. the game with the mod (dev client)
cd mod && ./gradlew runClient

# 2. the bridge
cd bridge && npm install && npm run build

# 3. register it with Claude Code
claude mcp add mc-control -- node C:/Users/Eneas/Documents/minecraft-control/bridge/dist/index.js
```

To control your own mod in the same game, add this mod's jar to its dev run, e.g. in the
other project's `build.gradle`: `dependencies { runtimeOnly files("<path>/mod/build/libs/mc-control-0.1.0.jar") }`
(or use `include`/`modLocalRuntime` as your Loom version prefers).

The port can be changed with `MC_CONTROL_PORT` (set for both the game and the bridge).

## Tools

`get_state`, `press_key`, `look`, `select_slot`, `click_slot`, `mouse`, `close_screen`,
`chat`, `wait`, `screenshot`. Key names are Minecraft's, e.g. `key.keyboard.r`, `key.mouse.right`.

## Security

The server binds to `127.0.0.1` only and has no authentication: any local process can
control the client while it's running. Keep it out of anything you distribute.
