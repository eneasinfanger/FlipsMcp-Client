import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";
import { spawn, type ChildProcess } from "node:child_process";
import { closeSync, existsSync, openSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";

const PORT = process.env.FLIPSMCP_PORT ?? "25580";
const URL = `http://127.0.0.1:${PORT}/command`;
const GRADLEW = process.platform === "win32" ? "gradlew.bat" : "gradlew";
const hasGradlew = (dir: string) => existsSync(join(dir, GRADLEW));

/** Project whose `runClient` task dev mode starts: the projectDir argument, else MC_PROJECT_DIR. No guessing. */
function resolveProjectDir(arg?: string): string {
  const candidate = arg ?? process.env.MC_PROJECT_DIR;
  if (!candidate) {
    throw new Error("No game to launch configured. Pass `command` (or set MC_CLIENT_COMMAND) to start a normal Fabric client, or `projectDir` (or set MC_PROJECT_DIR) to run a mod project's runClient.");
  }
  const dir = resolve(candidate);
  if (!hasGradlew(dir)) {
    throw new Error(`No ${GRADLEW} in ${dir}. Pass projectDir pointing at the Gradle project that has the runClient task.`);
  }
  return dir;
}
const LAUNCH_LOG = join(tmpdir(), "flipsmcp-game.log");

async function send(body: Record<string, unknown>, timeoutMs = 130_000): Promise<any> {
  let res: Response;
  try {
    res = await fetch(URL, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch {
    throw new Error(
      `Cannot reach the Minecraft client at ${URL}. Is the game running with the FlipsMcp Client mod (dev client or a normal Fabric client with the mod jar installed)? (launch_game starts it.)`,
    );
  }
  const json: any = await res.json();
  if (!res.ok || json.error) throw new Error(json.error ?? `HTTP ${res.status}`);
  return json;
}

const text = (value: unknown) => ({
  content: [{ type: "text" as const, text: JSON.stringify(value, null, 2) }],
});

const server = new McpServer({ name: "flipsmcp", version: "0.2.0" });

/** Registers a tool that forwards its arguments to the mod as `{action, ...args}`. */
function forward<S extends z.ZodRawShape>(
  name: string,
  action: string,
  description: string,
  inputSchema: S,
) {
  const handler = async (args: any) => text(await send({ action, ...args }));
  (server.registerTool as any).call(server, name, { description, inputSchema }, handler);
}

// ------------------------------------------------------------------ state

forward(
  "get_state",
  "state",
  "Player position, velocity, rotation, health, game mode, dimension, selected hotbar slot, inventory (slot -1 = off hand, 0-8 hotbar, 9-35 main), crosshair target (block position and id, or entity), open screen, GUI size, pause state and the game tick.",
  {},
);

forward(
  "get_entities",
  "entities",
  'Entities around the player with type, position, velocity and distance, nearest first, plus `total` matches and the game tick. Filter with `type` (substring of the entity id such as "ender_pearl", or a list of them), `excludeSelf` and `limit` to keep the output small. side "client" (default) is what the client knows; "server" asks the integrated server (singleplayer only) for what really exists, which differs when the client lags behind.',
  {
    radius: z.number().min(1).max(256).optional(),
    type: z.union([z.string(), z.array(z.string())]).optional(),
    limit: z.number().int().min(1).max(1000).optional(),
    excludeSelf: z.boolean().optional(),
    side: z.enum(["client", "server"]).optional(),
  },
);

forward(
  "get_chat",
  "get_chat",
  "Messages the game printed, each with an id, the game tick it arrived at, a wall-clock timestamp (`time` ISO UTC, `timeMillis` epoch ms) and a `kind`: \"chat\" (player chat), \"game\" (system/command feedback) or \"actionbar\" (overlay text above the hotbar). Pass `since` (a previous lastId) to get only newer ones.",
  { since: z.number().int().min(0).optional() },
);

forward(
  "get_log",
  "get_log",
  "Last lines of the game's latest.log, optionally only lines matching a regular expression (use this for errors and stack traces). Set `maxLineLength` to truncate very long lines so big requests stay small.",
  {
    lines: z.number().int().min(1).max(2000).optional(),
    filter: z.string().optional(),
    maxLineLength: z.number().int().min(20).max(10000).optional(),
  },
);

server.registerTool(
  "screenshot",
  { description: "Take a screenshot of the game window.", inputSchema: {} },
  async () => {
    const { png } = await send({ action: "screenshot" });
    return { content: [{ type: "image" as const, data: png, mimeType: "image/png" }] };
  },
);

// ------------------------------------------------------------------ input

forward(
  "press_key",
  "key",
  'Press a key or mouse button by its Minecraft key name, e.g. "key.keyboard.r", "key.keyboard.space", "key.keyboard.left.shift", "key.keyboard.escape" (opens the pause menu in-game), "key.mouse.left", "key.mouse.right". In-game it triggers the bound action; with a screen open, keyboard keys go to the screen. mode "tap" (default) holds for `ticks` game ticks (default 2), "down"/"up" hold and release manually. `modifiers` is a bit mask (1 shift, 2 ctrl, 4 alt) passed to screens. Unknown key names are an error.',
  {
    key: z.string(),
    mode: z.enum(["tap", "down", "up"]).optional(),
    ticks: z.number().int().min(1).max(200).optional(),
    modifiers: z.number().int().min(0).max(15).optional(),
  },
);

forward(
  "look",
  "look",
  "Rotate the player. yaw/pitch set absolute angles (yaw 0 = south, 90 = west, 180 = north, -90 = east; pitch -90 up, 90 down). dyaw/dpitch turn relative to the current view.",
  {
    yaw: z.number().optional(),
    pitch: z.number().optional(),
    dyaw: z.number().optional(),
    dpitch: z.number().optional(),
  },
);

forward("select_slot", "select_slot", "Select a hotbar slot (0-8).", {
  slot: z.number().int().min(0).max(8),
});

forward(
  "scroll",
  "scroll",
  "Scroll the mouse wheel: inside an open screen at x/y (GUI coordinates, default centre), or in-game to change the hotbar slot (dy > 0 = wheel up = previous slot).",
  {
    dy: z.number(),
    dx: z.number().optional(),
    x: z.number().optional(),
    y: z.number().optional(),
  },
);

forward(
  "click_slot",
  "click_slot",
  "Click a slot of the open container menu (the player inventory counts even without a screen: 0 crafting result, 1-4 crafting, 5-8 armor, 9-35 main inventory, 36-44 hotbar, 45 off hand). type is PICKUP (default), QUICK_MOVE, SWAP (button = hotbar index 0-8), THROW, CLONE, QUICK_CRAFT or PICKUP_ALL.",
  {
    slot: z.number().int(),
    button: z.number().int().optional(),
    type: z
      .enum(["PICKUP", "QUICK_MOVE", "SWAP", "CLONE", "THROW", "QUICK_CRAFT", "PICKUP_ALL"])
      .optional(),
  },
);

forward("pause", "pause", "Open the pause menu (in-game, no screen open).", {});
forward("close_screen", "close_screen", "Close the open screen or container, if any.", {});

forward(
  "chat",
  "chat",
  'Send a chat message, or a command if it starts with "/" (e.g. "/give @s ender_pearl 16"). Returns the messages the game printed in the following `waitTicks` ticks (default 10), which is where command errors and results show up. If several chats are sent close together (e.g. in a batch), each message is returned by only one of them: the latest chat sent before it arrived.',
  { text: z.string(), waitTicks: z.number().int().min(1).max(200).optional() },
);

forward(
  "wait",
  "wait",
  "Wait for a number of game ticks (20 per second) before returning. The argument is `ticks` (also inside a batch step).",
  { ticks: z.number().int().min(1).max(1200) },
);

forward(
  "batch",
  "batch",
  'Run several actions with exact tick timing. `steps` is a list of action objects using the mod\'s action names (key, look, select_slot, click_slot, chat, mouse, click_widget, type, scroll, pause, close_screen, wait, ...) with their arguments, e.g. {"action":"key","key":"key.keyboard.r"}. Each step may have "delay": ticks after the previous step (default 0 = the same tick). Returns one result per step, each stamped with the game `tick` at which that step finished (the same clock as `tick` in get_state and get_chat; the final `tick` is when the whole batch finished). For tick-precise physics work, freeze the world with the chat step {\"action\":\"chat\",\"text\":\"/tick freeze\"} and advance it with \"/tick step N\" (singleplayer; the tick counter here is the client tick and keeps running). Steps may also be `state` or `entities` (same arguments as get_entities, e.g. {"action":"entities","type":"ender_pearl","limit":1}) to sample the world at exact ticks; `wait` takes `ticks` and DOES delay the steps after it (a step starts at the sum of the delays and waits before it). Anything time-sensitive belongs in ONE batch: the game keeps running between separate tool calls (100+ ticks can pass). A bad step reports its own error (with its step number) without stopping the others. Batches that are still running are cancelled when a new batch starts unless `cancelPrevious` is false; see cancel_batch.',
  {
    cancelPrevious: z.boolean().optional(),
    steps: z
      .array(z.object({ action: z.string(), delay: z.number().int().min(0).max(1200).optional() }).passthrough())
      .min(1)
      .max(100),
  },
);

forward(
  "cancel_batch",
  "cancel_batch",
  "Cancel all batches that are still running in the game (e.g. after an interrupted call). Their remaining steps are not executed. Keys already held down stay down: release them with press_key mode \"up\".",
  {},
);

// ---------------------------------------------------------------- screens

forward(
  "get_screen",
  "get_screen",
  "Describe the open screen: its widgets (index, label, bounds, centre, active/focused, text box values) and, for inventories, every slot with its centre and item. Coordinates are GUI-scaled, as used by mouse.",
  {},
);

forward(
  "click_widget",
  "click_widget",
  'Click a widget of the open screen by its label (case-insensitive, exact match preferred, otherwise substring; world list entries are labelled with the world name) or by its index from get_screen.',
  {
    label: z.string().optional(),
    index: z.number().int().min(0).optional(),
    button: z.number().int().min(0).max(7).optional(),
  },
);

forward(
  "mouse",
  "mouse",
  "Move the cursor and/or click inside an open screen, in GUI-scaled coordinates. mode: click (default) or move. button: 0 left, 1 right, 2 middle. modifiers: 1 shift, 2 ctrl, 4 alt. For in-game clicks use press_key with key.mouse.left / key.mouse.right.",
  {
    x: z.number(),
    y: z.number(),
    mode: z.enum(["click", "move"]).optional(),
    button: z.number().int().min(0).max(7).optional(),
    modifiers: z.number().int().min(0).max(15).optional(),
  },
);

forward(
  "type_text",
  "type",
  "Type text into the focused widget of the open screen (click a text box first), e.g. a world name or the creative inventory search.",
  { text: z.string() },
);

// ---------------------------------------------------------------- process

let child: ChildProcess | undefined;
let childExit: { code: number | null; signal: string | null } | undefined;

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

async function tryState(): Promise<any | undefined> {
  try {
    return await send({ action: "state" }, 3000);
  } catch {
    return undefined;
  }
}

function tailOfLaunchLog(lines = 25): string {
  try {
    return readFileSync(LAUNCH_LOG, "utf8").split(/\r?\n/).slice(-lines).join("\n");
  } catch {
    return "";
  }
}

server.registerTool(
  "launch_game",
  {
    description:
      "Start Minecraft with the FlipsMcp mod and wait until the control server answers. Two modes: \"dev\" runs `gradlew runClient` of a mod project (project dir is the projectDir argument, else MC_PROJECT_DIR; required, there is no default); \"client\" starts a normal Fabric client (with the mod jar in its mods folder) by running a shell `command` (or MC_CLIENT_COMMAND), e.g. a Prism Launcher or custom java command line; `{world}` in it is replaced by the world name. mode defaults to \"client\" if a command is given or MC_CLIENT_COMMAND is set, else \"dev\" (which errors unless projectDir or MC_PROJECT_DIR is set). `world` (singleplayer world folder name, letters/digits/space/_.-) jumps straight into a world (dev: always; client: only if the command contains {world}). Returns the state, or the end of the launch log if the game died. Does nothing if a client already answers.",
    inputSchema: {
      mode: z.enum(["dev", "client"]).optional(),
      command: z.string().optional(),
      cwd: z.string().optional(),
      projectDir: z.string().optional(),
      world: z.string().regex(/^[A-Za-z0-9 _.\-]+$/).optional(),
      timeoutSeconds: z.number().int().min(10).max(900).optional(),
    },
  },
  async ({ mode, command: clientCommand, cwd, projectDir, world, timeoutSeconds }) => {
    const existing = await tryState();
    if (existing) return text({ alreadyRunning: true, state: existing });

    const template = clientCommand ?? process.env.MC_CLIENT_COMMAND;
    const effectiveMode = mode ?? (template ? "client" : "dev");

    let dir: string;
    let command: string;
    const notes: string[] = [];
    if (effectiveMode === "client") {
      if (!template) {
        return text({ error: "mode \"client\" needs a `command` argument or the MC_CLIENT_COMMAND environment variable." });
      }
      dir = resolve(cwd ?? process.env.MC_CLIENT_CWD ?? process.cwd());
      if (world && !template.includes("{world}")) notes.push("world ignored: the command has no {world} placeholder");
      command = template.replaceAll("{world}", world ?? "");
    } else {
      try {
        dir = resolveProjectDir(projectDir);
      } catch (e) {
        return text({ error: String((e as Error).message) });
      }
      // Absolute, quoted path: a bare "gradlew.bat" is not found by cmd.exe when cwd is not on its search path.
      command = `"${join(dir, GRADLEW)}" runClient --console=plain`;
      if (world) command += ` --args="--quickPlaySingleplayer \\"${world}\\""`;
    }

    const fd = openSync(LAUNCH_LOG, "w");
    childExit = undefined;
    child = spawn(command, { cwd: dir, shell: true, stdio: ["ignore", fd, fd], windowsHide: true });
    closeSync(fd);
    child.on("exit", (code, signal) => {
      childExit = { code, signal };
    });

    const deadline = Date.now() + (timeoutSeconds ?? 240) * 1000;
    while (Date.now() < deadline) {
      await sleep(2000);
      // Launchers may hand off to the game and exit cleanly; only a failure counts as the game dying.
      const exited = childExit as { code: number | null; signal: string | null } | undefined;
      if (exited && !(effectiveMode === "client" && exited.code === 0)) {
        return text({ error: "game exited during launch", exit: exited, log: tailOfLaunchLog() });
      }
      const state = await tryState();
      if (state && (world ? state.inWorld : state.screen !== "GenericMessageScreen")) {
        return text({ launched: true, mode: effectiveMode, pid: child.pid, state, ...(notes.length ? { notes } : {}) });
      }
    }
    return text({ error: "timed out waiting for the game", log: tailOfLaunchLog() });
  },
);

server.registerTool(
  "game_status",
  {
    description:
      "Whether the client answers, whether the process started by launch_game is alive (or how it exited), and the end of its launch log if it died.",
    inputSchema: {},
  },
  async () => {
    const state = await tryState();
    const running = !!child && !childExit;
    return text({
      reachable: !!state,
      launchedByBridge: !!child,
      processRunning: running,
      exit: childExit,
      ...(child && !running ? { log: tailOfLaunchLog() } : {}),
    });
  },
);

server.registerTool(
  "quit_game",
  {
    description:
      "Close the game cleanly (the mod calls Minecraft.stop, which saves the world). If the process started by launch_game is still alive afterwards it is killed; a client started by someone else is only asked to quit.",
    inputSchema: {},
  },
  async () => {
    try {
      await send({ action: "quit" }, 5000);
    } catch {
      /* not reachable: maybe already gone */
    }
    const deadline = Date.now() + 30_000;
    while (Date.now() < deadline && (await tryState())) await sleep(1000);
    const stillUp = !!(await tryState());

    let killed = false;
    if (child && !childExit) {
      await sleep(2000);
      if (!childExit) {
        if (process.platform === "win32") {
          spawn("taskkill", ["/PID", String(child.pid), "/T", "/F"], { stdio: "ignore" });
        } else {
          child.kill("SIGKILL");
        }
        killed = true;
      }
    }
    return text({ stillAnswering: stillUp, killedLaunchedProcess: killed });
  },
);

await server.connect(new StdioServerTransport());
