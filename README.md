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

- **State:** `get_state`, `get_entities` (client or integrated-server side; `type`, `limit`, `excludeSelf` filters, nearest first), `get_chat`, `get_log`, `screenshot`
- **Input:** `press_key` (with modifiers), `look`, `select_slot`, `scroll`, `click_slot`, `mouse`, `type_text`, `pause`, `close_screen`
- **Screens:** `get_screen` (widgets with labels and bounds, inventory slots with positions), `click_widget` (by label or index)
- **Commands:** `chat` returns the messages the game printed in reply, so command errors are visible
- **Timing:** `wait`, `batch` (several actions with per-step tick delays; same tick by default; results are stamped with the game tick and steps may be `state`/`entities` samples), `cancel_batch`. The game keeps running between tool calls, so time-sensitive sequences belong in one batch
- **Process:** `launch_game` (runs `gradlew runClient`, optionally straight into a world), `game_status`, `quit_game`

Key names are Minecraft's, e.g. `key.keyboard.r`, `key.mouse.right`. All commands run at the start of a game tick.
`launch_game` uses its `projectDir` argument, else `MC_PROJECT_DIR`, else the bridge's working directory if it contains a gradlew, else this repo's `mod/`.

Known gaps: titles and subtitles are not captured by `get_chat`, and in-game mouse movement is only possible through `look`.

## Security

The server binds to `127.0.0.1` only and has no authentication: any local process can
control the client while it's running. Keep it out of anything you distribute.
