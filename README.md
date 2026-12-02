# FlipsMcp-Client

Lets an MCP client (e.g. Claude Code) drive a running Minecraft client: key and mouse
input, looking around, hotbar/inventory clicks, chat/commands, state and screenshots.
Works with a mod development client (`gradlew runClient`) **and** with a normal Fabric
client (launcher/modpack instance). Don't ship it in released mods or public modpacks.

```
Claude Code ──stdio──▶ bridge (TypeScript, MCP) ──HTTP 127.0.0.1:25580──▶ mod (Fabric, in the game)
```

Target: Minecraft 26.1.2, Fabric (loader ≥ 0.20.1, Fabric API), Java 25.

## Setup

```sh
# 1. build the mod jar (mod/build/libs/flipsmcp-client-<version>.jar)
cd mod && ./gradlew build

# 2. build the bridge
cd bridge && npm install && npm run build

# 3. register it with Claude Code
claude mcp add flipsmcp -- node C:/Users/Eneas/Documents/FlipsMcp-Client/bridge/dist/index.js
```

Then get the mod into a game, either way:

- **Normal Fabric client:** copy the jar into the instance's `mods` folder (Fabric Loader and
  Fabric API must be installed, as for any mod). No Gradle needed to play.
- **Dev client:** `cd mod && ./gradlew runClient`. To control your own mod in the same game, add
  this jar to its dev run, e.g. in the other project's `build.gradle`:
  `dependencies { runtimeOnly files("<path>/mod/build/libs/flipsmcp-client-0.1.0.jar") }`
  (or use `include`/`modLocalRuntime` as your Loom version prefers).

You can start the game yourself or let `launch_game` do it (see below).

The port can be changed with `FLIPSMCP_PORT` (set for both the game and the bridge).

## Tools

- **State:** `get_state`, `get_entities` (client or integrated-server side; `type`, `limit`, `excludeSelf` filters, nearest first), `get_chat`, `get_log`, `screenshot`
- **Input:** `press_key` (with modifiers), `look`, `select_slot`, `scroll`, `click_slot`, `mouse`, `type_text`, `pause`, `close_screen`
- **Screens:** `get_screen` (widgets with labels and bounds, inventory slots with positions), `click_widget` (by label or index)
- **Commands:** `chat` returns the messages the game printed in reply, so command errors are visible
- **Timing:** `wait`, `batch` (several actions with per-step tick delays; same tick by default; results are stamped with the game tick and steps may be `state`/`entities` samples), `cancel_batch`. The game keeps running between tool calls, so time-sensitive sequences belong in one batch
- **Process:** `launch_game` (dev client or normal client, optionally straight into a world), `game_status`, `quit_game`

Key names are Minecraft's, e.g. `key.keyboard.r`, `key.mouse.right`. All commands run at the start of a game tick.

### `launch_game` modes

- `mode: "dev"` runs `gradlew runClient` in the `projectDir` argument, else `MC_PROJECT_DIR`. There is
  no default: without one of them it returns an error.
- `mode: "client"` runs a shell command that starts a normal Fabric client: the `command` argument,
  else `MC_CLIENT_COMMAND` (working directory: `cwd`, else `MC_CLIENT_CWD`, else the bridge's). `{world}`
  in the command is replaced by the `world` argument, so the game can jump into a world; without the
  placeholder `world` is ignored. A launcher process that exits with code 0 after handing off is fine.
- If `mode` is omitted it is `"client"` when a command is given/configured, otherwise `"dev"`. If
  neither a command nor a project directory is configured, `launch_game` returns an error.

Example `MC_CLIENT_COMMAND` values (set it in the MCP server's environment, e.g. `claude mcp add -e ...`):

```
prismlauncher --launch "Fabric 26.1.2" --world "{world}"
"C:\Program Files (x86)\Minecraft Launcher\MinecraftLauncher.exe"
```

The official launcher has no command-line launch or quick-play options, so with it `launch_game` only
waits for the game you start by hand; with Prism (or any command that starts the game) it is fully automatic.
`quit_game` asks the mod to close the game cleanly in both modes.

Known gaps: titles and subtitles are not captured by `get_chat`, and in-game mouse movement is only possible through `look`.

## Security

The server binds to `127.0.0.1` only and has no authentication: any local process can
control the client while it's running. Keep it out of anything you distribute.
