import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";

const PORT = process.env.MC_CONTROL_PORT ?? "25580";
const URL = `http://127.0.0.1:${PORT}/command`;

async function send(body: Record<string, unknown>): Promise<any> {
  let res: Response;
  try {
    res = await fetch(URL, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
  } catch {
    throw new Error(
      `Cannot reach the Minecraft client at ${URL}. Is the game running with the mc-control mod?`,
    );
  }
  const json: any = await res.json();
  if (!res.ok) throw new Error(json.error ?? `HTTP ${res.status}`);
  return json;
}

const text = (value: unknown) => ({
  content: [{ type: "text" as const, text: JSON.stringify(value, null, 2) }],
});

const server = new McpServer({ name: "mc-control", version: "0.1.0" });

server.registerTool(
  "get_state",
  {
    description:
      "Player position, rotation, health, selected hotbar slot, inventory (slot -1 = off hand, 0-8 hotbar, 9-35 main), open screen, GUI size and crosshair target.",
    inputSchema: {},
  },
  async () => text(await send({ action: "state" })),
);

server.registerTool(
  "press_key",
  {
    description:
      'Press a key or mouse button by its Minecraft key name, e.g. "key.keyboard.r", "key.keyboard.space", "key.keyboard.left.shift", "key.mouse.left", "key.mouse.right". In-game it triggers the bound action; with a screen open, keyboard keys go to the screen. mode "tap" (default) holds for `ticks` game ticks (default 2), "down"/"up" hold and release manually.',
    inputSchema: {
      key: z.string(),
      mode: z.enum(["tap", "down", "up"]).optional(),
      ticks: z.number().int().min(1).max(200).optional(),
    },
  },
  async (args) => text(await send({ action: "key", ...args })),
);

server.registerTool(
  "look",
  {
    description:
      "Rotate the player. yaw/pitch set absolute angles (yaw 0 = south, 90 = west, 180 = north, -90 = east; pitch -90 up, 90 down). dyaw/dpitch turn relative to the current view.",
    inputSchema: {
      yaw: z.number().optional(),
      pitch: z.number().optional(),
      dyaw: z.number().optional(),
      dpitch: z.number().optional(),
    },
  },
  async (args) => text(await send({ action: "look", ...args })),
);

server.registerTool(
  "select_slot",
  {
    description: "Select a hotbar slot (0-8).",
    inputSchema: { slot: z.number().int().min(0).max(8) },
  },
  async (args) => text(await send({ action: "select_slot", ...args })),
);

server.registerTool(
  "click_slot",
  {
    description:
      "Click a slot of the open container menu (the player inventory screen counts: 0 crafting result, 1-4 crafting, 5-8 armor, 9-35 main inventory, 36-44 hotbar, 45 off hand). type is PICKUP (default), QUICK_MOVE, SWAP (button = hotbar index 0-8), THROW, CLONE, QUICK_CRAFT or PICKUP_ALL.",
    inputSchema: {
      slot: z.number().int(),
      button: z.number().int().optional(),
      type: z
        .enum(["PICKUP", "QUICK_MOVE", "SWAP", "CLONE", "THROW", "QUICK_CRAFT", "PICKUP_ALL"])
        .optional(),
    },
  },
  async (args) => text(await send({ action: "click_slot", ...args })),
);

server.registerTool(
  "mouse",
  {
    description:
      "Move the cursor and/or click inside an open screen, in GUI-scaled coordinates (get_state returns window.guiWidth/guiHeight). mode: click (default) or move. button: 0 left, 1 right, 2 middle. For in-game clicks use press_key with key.mouse.left / key.mouse.right.",
    inputSchema: {
      x: z.number(),
      y: z.number(),
      mode: z.enum(["click", "move"]).optional(),
      button: z.number().int().min(0).max(7).optional(),
    },
  },
  async (args) => text(await send({ action: "mouse", ...args })),
);

server.registerTool(
  "close_screen",
  { description: "Close the open screen or container, if any.", inputSchema: {} },
  async () => text(await send({ action: "close_screen" })),
);

server.registerTool(
  "chat",
  {
    description: 'Send a chat message, or a command if it starts with "/" (e.g. "/give @s ender_pearl 16").',
    inputSchema: { text: z.string() },
  },
  async (args) => text(await send({ action: "chat", ...args })),
);

server.registerTool(
  "wait",
  {
    description: "Wait for a number of game ticks (20 per second) before returning.",
    inputSchema: { ticks: z.number().int().min(1).max(1200) },
  },
  async (args) => text(await send({ action: "wait", ...args })),
);

server.registerTool(
  "screenshot",
  { description: "Take a screenshot of the game window.", inputSchema: {} },
  async () => {
    const { png } = await send({ action: "screenshot" });
    return { content: [{ type: "image" as const, data: png, mimeType: "image/png" }] };
  },
);

await server.connect(new StdioServerTransport());
