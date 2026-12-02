package ch.eneas.mccontrol;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Pattern;

/**
 * The commands the bridge can send. Everything here runs on the client thread, at the start
 * of a game tick, so several actions of one batch really happen in the same tick.
 */
final class Actions {
	private Actions() {
	}

	/** Commands from the HTTP threads, drained at the start of the next client tick. */
	static final ConcurrentLinkedQueue<Runnable> QUEUE = new ConcurrentLinkedQueue<>();

	private record Delayed(int[] ticksLeft, Runnable task) {
	}

	private record Message(int id, int tick, long time, String kind, String text) {
	}

	private static final List<Delayed> DELAYED = new ArrayList<>();
	private static final Deque<Message> MESSAGES = new ArrayDeque<>();
	private static final int MAX_MESSAGES = 500;
	private static int nextMessageId = 1;
	private static int tickCount;

	static void tick(Minecraft client) {
		tickCount++;
		Runnable command;
		while ((command = QUEUE.poll()) != null) {
			command.run();
		}
		Iterator<Delayed> it = DELAYED.iterator();
		List<Runnable> due = new ArrayList<>();
		while (it.hasNext()) {
			Delayed delayed = it.next();
			if (--delayed.ticksLeft()[0] <= 0) {
				due.add(delayed.task());
				it.remove();
			}
		}
		due.forEach(Runnable::run);
	}

	static void recordMessage(String kind, String text) {
		synchronized (MESSAGES) {
			MESSAGES.addLast(new Message(nextMessageId++, tickCount, System.currentTimeMillis(), kind, text));
			while (MESSAGES.size() > MAX_MESSAGES) {
				MESSAGES.removeFirst();
			}
		}
	}

	private static JsonArray messagesSince(int sinceId) {
		JsonArray array = new JsonArray();
		synchronized (MESSAGES) {
			for (Message m : MESSAGES) {
				if (m.id() > sinceId) {
					JsonObject o = new JsonObject();
					o.addProperty("id", m.id());
					o.addProperty("tick", m.tick());
						o.addProperty("time", java.time.Instant.ofEpochMilli(m.time()).toString());
						o.addProperty("timeMillis", m.time());
					o.addProperty("kind", m.kind());
					o.addProperty("text", m.text());
					array.add(o);
				}
			}
		}
		return array;
	}

	private static int lastMessageId() {
		synchronized (MESSAGES) {
			return nextMessageId - 1;
		}
	}

	/** Runs the task at the start of a tick that is at least {@code ticks} ticks away. */
	private static void after(int ticks, Runnable task) {
		DELAYED.add(new Delayed(new int[]{Math.max(1, ticks)}, task));
	}

	static void run(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) throws Exception {
		String action = need(req, "action").getAsString();
		switch (action) {
			case "state" -> out.complete(state(client));
			case "key" -> key(client, req, out);
			case "mouse" -> mouse(client, req, out);
			case "scroll" -> scroll(client, req, out);
			case "type" -> type(client, req, out);
			case "look" -> look(client, req, out);
			case "select_slot" -> {
				LocalPlayer player = requirePlayer(client);
				player.getInventory().setSelectedSlot(need(req, "slot").getAsInt());
				out.complete(ok());
			}
			case "click_slot" -> clickSlot(client, req, out);
			case "get_screen" -> out.complete(screenInfo(client));
			case "click_widget" -> clickWidget(client, req, out);
			case "close_screen" -> {
				LocalPlayer player = requirePlayer(client);
				if (client.screen != null) {
					if (player.containerMenu != player.inventoryMenu) {
						player.closeContainer();
					} else {
						client.screen.onClose();
					}
				}
				out.complete(ok());
			}
			case "pause" -> {
				requirePlayer(client);
				if (client.screen == null) {
					client.pauseGame(false);
				}
				out.complete(ok());
			}
			case "chat" -> chat(client, req, out);
			case "get_chat" -> {
				JsonObject o = new JsonObject();
				o.add("messages", messagesSince(req.has("since") ? need(req, "since").getAsInt() : 0));
				o.addProperty("lastId", lastMessageId());
				out.complete(o);
			}
			case "get_log" -> out.complete(log(req));
			case "entities" -> entities(client, req, out);
			case "wait" -> after(need(req, "ticks").getAsInt(), () -> out.complete(ok()));
			case "batch" -> batch(client, req, out);
			case "screenshot" -> screenshot(client, out);
			case "quit" -> {
				out.complete(ok());
				client.stop();
			}
			default -> throw new IllegalArgumentException("unknown action: " + action);
		}
	}

	/** A required argument; a missing one is reported by name instead of as a NullPointerException. */
	private static JsonElement need(JsonObject req, String name) {
		JsonElement value = req.get(name);
		if (value == null || value.isJsonNull()) {
			String action = req.has("action") ? " for action \"" + req.get("action").getAsString() + "\"" : "";
			throw new IllegalArgumentException("missing argument \"" + name + "\"" + action);
		}
		return value;
	}

	private static JsonObject ok() {
		JsonObject o = new JsonObject();
		o.addProperty("ok", true);
		return o;
	}

	private static JsonObject error(Throwable t) {
		JsonObject o = new JsonObject();
		o.addProperty("error", String.valueOf(t));
		return o;
	}

	private static LocalPlayer requirePlayer(Minecraft client) {
		if (client.player == null) {
			throw new IllegalStateException("not in a world");
		}
		return client.player;
	}

	// ---------------------------------------------------------------- state

	private static JsonObject state(Minecraft client) {
		JsonObject o = new JsonObject();
		o.addProperty("tick", tickCount);
		o.addProperty("inWorld", client.player != null);
		o.addProperty("screen", client.screen == null ? null : client.screen.getClass().getSimpleName());
		if (client.screen != null) {
			o.addProperty("screenTitle", client.screen.getTitle().getString());
		}
		o.addProperty("mouseGrabbed", client.mouseHandler.isMouseGrabbed());
		o.addProperty("paused", client.isPaused());
		JsonObject window = new JsonObject();
		window.addProperty("guiWidth", client.getWindow().getGuiScaledWidth());
		window.addProperty("guiHeight", client.getWindow().getGuiScaledHeight());
		o.add("window", window);
		LocalPlayer player = client.player;
		if (player == null) {
			return o;
		}
		o.add("pos", vec(player.position()));
		o.add("velocity", vec(player.getDeltaMovement()));
		o.addProperty("yaw", player.getYRot());
		o.addProperty("pitch", player.getXRot());
		o.addProperty("health", player.getHealth());
		o.addProperty("food", player.getFoodData().getFoodLevel());
		o.addProperty("onGround", player.onGround());
		o.addProperty("dimension", player.level().dimension().identifier().toString());
		if (client.gameMode != null) {
			o.addProperty("gameMode", client.gameMode.getPlayerMode().getName());
		}
		if (client.getSingleplayerServer() != null) {
			o.addProperty("singleplayer", true);
		}

		HitResult hit = client.hitResult;
		if (hit != null) {
			JsonObject target = new JsonObject();
			target.addProperty("type", hit.getType().name());
			if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK) {
				BlockPos pos = block.getBlockPos();
				target.addProperty("x", pos.getX());
				target.addProperty("y", pos.getY());
				target.addProperty("z", pos.getZ());
				target.addProperty("face", block.getDirection().getName());
				target.addProperty("block", BuiltInRegistries.BLOCK
						.getKey(client.level.getBlockState(pos).getBlock()).toString());
			} else if (hit instanceof EntityHitResult entity) {
				target.addProperty("entity", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getEntity().getType()).toString());
			}
			o.add("target", target);
		}

		Inventory inventory = player.getInventory();
		o.addProperty("selectedSlot", inventory.getSelectedSlot());
		JsonArray items = new JsonArray();
		NonNullList<ItemStack> stacks = inventory.getNonEquipmentItems();
		for (int i = 0; i < stacks.size(); i++) {
			addItem(items, i, stacks.get(i));
		}
		addItem(items, -1, player.getOffhandItem());
		o.add("inventory", items);
		ItemStack carried = player.containerMenu.getCarried();
		if (!carried.isEmpty()) {
			JsonObject c = new JsonObject();
			c.addProperty("item", BuiltInRegistries.ITEM.getKey(carried.getItem()).toString());
			c.addProperty("count", carried.getCount());
			o.add("carried", c);
		}
		return o;
	}

	private static JsonObject vec(Vec3 v) {
		JsonObject o = new JsonObject();
		o.addProperty("x", v.x);
		o.addProperty("y", v.y);
		o.addProperty("z", v.z);
		return o;
	}

	/** Slot -1 is the off hand. */
	private static void addItem(JsonArray items, int slot, ItemStack stack) {
		if (stack.isEmpty()) {
			return;
		}
		JsonObject item = new JsonObject();
		item.addProperty("slot", slot);
		item.addProperty("item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
		item.addProperty("count", stack.getCount());
		items.add(item);
	}

	// ------------------------------------------------------------- entities

	/** side: "client" (default) or "server" (singleplayer only, what the server really has). */
	private static void entities(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		LocalPlayer player = requirePlayer(client);
		double radius = req.has("radius") ? need(req, "radius").getAsDouble() : 32;
		String side = req.has("side") ? need(req, "side").getAsString() : "client";
		if (side.equals("server")) {
			MinecraftServer server = client.getSingleplayerServer();
			if (server == null) {
				throw new IllegalStateException("not in singleplayer");
			}
			server.execute(() -> {
				try {
					ServerPlayer serverPlayer = server.getPlayerList().getPlayer(player.getUUID());
					if (serverPlayer == null) {
						throw new IllegalStateException("server player not found");
					}
					out.complete(entityList(serverPlayer.level(), serverPlayer, radius, req));
				} catch (Throwable t) {
					out.completeExceptionally(t);
				}
			});
		} else {
			out.complete(entityList(client.level, player, radius, req));
		}
	}

	/** Optional req filters: type (substring of the id, or a list of them), excludeSelf, limit. Nearest first. */
	private static JsonObject entityList(Level level, Entity center, double radius, JsonObject req) {
		List<String> types = new ArrayList<>();
		if (req.has("type")) {
			JsonElement t = req.get("type");
			if (t.isJsonArray()) {
				t.getAsJsonArray().forEach(e -> types.add(e.getAsString().toLowerCase()));
			} else {
				types.add(t.getAsString().toLowerCase());
			}
		}
		boolean excludeSelf = req.has("excludeSelf") && req.get("excludeSelf").getAsBoolean();
		int limit = req.has("limit") ? req.get("limit").getAsInt() : Integer.MAX_VALUE;

		record Hit(Entity entity, double dist, String type) {
		}
		List<Hit> hits = new ArrayList<>();
		AABB box = center.getBoundingBox().inflate(radius);
		for (Entity e : level.getEntities((Entity) null, box)) {
			double dist = e.distanceTo(center);
			if (dist > radius || (excludeSelf && e == center)) {
				continue;
			}
			String type = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
			if (!types.isEmpty() && types.stream().noneMatch(type::contains)) {
				continue;
			}
			hits.add(new Hit(e, dist, type));
		}
		hits.sort(java.util.Comparator.comparingDouble(Hit::dist));

		JsonArray array = new JsonArray();
		for (Hit hit : hits.subList(0, Math.min(limit, hits.size()))) {
			Entity e = hit.entity();
			JsonObject o = new JsonObject();
			o.addProperty("type", hit.type());
			o.addProperty("id", e.getId());
			o.addProperty("self", e == center);
			o.addProperty("distance", hit.dist());
			o.add("pos", vec(e.position()));
			o.add("velocity", vec(e.getDeltaMovement()));
			array.add(o);
		}
		JsonObject o = new JsonObject();
		o.addProperty("tick", tickCount);
		o.addProperty("total", hits.size());
		o.add("entities", array);
		return o;
	}

	// ----------------------------------------------------------- input

	/**
	 * key: a name like "key.keyboard.r" or "key.mouse.left". mode: tap (default), down or up.
	 * With a screen open, keyboard keys go to the screen; otherwise they go to the key binds,
	 * exactly as a real key press would. modifiers: bit mask, 1 shift, 2 ctrl, 4 alt (for screens).
	 */
	private static void key(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		String name = need(req, "key").getAsString();
		InputConstants.Key key;
		try {
			key = InputConstants.getKey(name);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("unknown key name: " + name);
		}
		if (key == InputConstants.UNKNOWN || !key.getName().equals(name)) {
			throw new IllegalArgumentException("unknown key name: " + name);
		}
		String mode = req.has("mode") ? need(req, "mode").getAsString() : "tap";
		int hold = req.has("ticks") ? need(req, "ticks").getAsInt() : 2;
		int mods = req.has("modifiers") ? need(req, "modifiers").getAsInt() : 0;
		boolean keyboard = key.getType() == InputConstants.Type.KEYSYM;

		Runnable down = () -> {
			if (client.screen != null && keyboard) {
				client.screen.keyPressed(new KeyEvent(key.getValue(), 0, mods));
			} else if (client.screen == null && key.getValue() == GLFW.GLFW_KEY_ESCAPE && keyboard) {
				if (client.player != null) {
					client.pauseGame(false);
				}
			} else {
				KeyMapping.set(key, true);
				KeyMapping.click(key);
			}
		};
		Runnable up = () -> {
			if (client.screen != null && keyboard) {
				client.screen.keyReleased(new KeyEvent(key.getValue(), 0, mods));
			}
			KeyMapping.set(key, false);
		};

		switch (mode) {
			case "down" -> {
				down.run();
				out.complete(ok());
			}
			case "up" -> {
				up.run();
				out.complete(ok());
			}
			default -> {
				down.run();
				after(hold, () -> {
					up.run();
					out.complete(ok());
				});
			}
		}
	}

	private static void mouse(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		double x = need(req, "x").getAsDouble();
		double y = need(req, "y").getAsDouble();
		String mode = req.has("mode") ? need(req, "mode").getAsString() : "click";
		int button = req.has("button") ? need(req, "button").getAsInt() : 0;
		int mods = req.has("modifiers") ? need(req, "modifiers").getAsInt() : 0;
		mouseAt(client, x, y, mode.equals("click"), button, mods, out);
	}

	/** x/y are GUI-scaled coordinates (see window.guiWidth/guiHeight in state). Only for open screens. */
	private static void mouseAt(Minecraft client, double x, double y, boolean click, int button, int mods,
								CompletableFuture<JsonObject> out) {
		Screen screen = client.screen;
		if (screen == null) {
			throw new IllegalStateException("no screen open; use key with key.mouse.left / key.mouse.right in-game");
		}
		MouseButtonEvent event = new MouseButtonEvent(x, y, new MouseButtonInfo(button, mods));
		screen.mouseMoved(x, y);
		if (click) {
			screen.mouseClicked(event, false);
			after(1, () -> {
				if (client.screen != null) {
					client.screen.mouseReleased(event);
				}
				out.complete(ok());
			});
		} else {
			out.complete(ok());
		}
	}

	/** Scrolls inside a screen at x/y, or changes the hotbar slot in-game (dy &gt; 0 = wheel up). */
	private static void scroll(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		double dx = req.has("dx") ? need(req, "dx").getAsDouble() : 0;
		double dy = req.has("dy") ? need(req, "dy").getAsDouble() : 0;
		if (client.screen != null) {
			double x = req.has("x") ? need(req, "x").getAsDouble() : client.screen.width / 2.0;
			double y = req.has("y") ? need(req, "y").getAsDouble() : client.screen.height / 2.0;
			client.screen.mouseMoved(x, y);
			client.screen.mouseScrolled(x, y, dx, dy);
		} else {
			Inventory inventory = requirePlayer(client).getInventory();
			int steps = (int) Math.signum(dy);
			inventory.setSelectedSlot(Math.floorMod(inventory.getSelectedSlot() - steps, 9));
		}
		out.complete(ok());
	}

	/** Types text into the focused widget of the open screen (e.g. a world name box). */
	private static void type(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		if (client.screen == null) {
			throw new IllegalStateException("no screen open");
		}
		need(req, "text").getAsString().codePoints()
				.forEach(cp -> client.screen.charTyped(new CharacterEvent(cp)));
		out.complete(ok());
	}

	/** yaw/pitch set absolute angles, dyaw/dpitch add to the current ones. */
	private static void look(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		LocalPlayer player = requirePlayer(client);
		float yaw = player.getYRot();
		float pitch = player.getXRot();
		if (req.has("yaw")) yaw = need(req, "yaw").getAsFloat();
		if (req.has("pitch")) pitch = need(req, "pitch").getAsFloat();
		if (req.has("dyaw")) yaw += need(req, "dyaw").getAsFloat();
		if (req.has("dpitch")) pitch += need(req, "dpitch").getAsFloat();
		player.setYRot(yaw);
		player.setXRot(Math.max(-90f, Math.min(90f, pitch)));
		out.complete(ok());
	}

	/** type: PICKUP (default), QUICK_MOVE, SWAP, THROW, ... Slot ids are those of the open container menu. */
	private static void clickSlot(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		LocalPlayer player = requirePlayer(client);
		int slot = need(req, "slot").getAsInt();
		int button = req.has("button") ? need(req, "button").getAsInt() : 0;
		ContainerInput type = ContainerInput.valueOf(req.has("type") ? need(req, "type").getAsString() : "PICKUP");
		client.gameMode.handleContainerInput(player.containerMenu.containerId, slot, button, type, player);
		out.complete(ok());
	}

	// --------------------------------------------------------------- chat

	/** Ticks at which chats were sent, oldest first, to attribute replies to the chat that caused them. */
	private static final List<int[]> CHAT_SENDS = new ArrayList<>();
	private static int chatSeq;

	/**
	 * Sends a message or command and returns what the game printed in the next few ticks. When
	 * several chats overlap (e.g. in one batch), each printed message is returned only by the
	 * most recently sent chat before it arrived, so no message shows up in two steps.
	 */
	private static void chat(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		LocalPlayer player = requirePlayer(client);
		int since = lastMessageId();
		int waitTicks = req.has("waitTicks") ? req.get("waitTicks").getAsInt() : 10;
		String text = need(req, "text").getAsString();
		int seq = ++chatSeq;
		CHAT_SENDS.add(new int[]{seq, tickCount});
		if (CHAT_SENDS.size() > 200) {
			CHAT_SENDS.remove(0);
		}
		if (text.startsWith("/")) {
			player.connection.sendCommand(text.substring(1));
		} else {
			player.connection.sendChat(text);
		}
		after(waitTicks, () -> {
			JsonObject o = ok();
			JsonArray mine = new JsonArray();
			for (JsonElement e : messagesSince(since)) {
				if (owner(e.getAsJsonObject().get("tick").getAsInt()) == seq) {
					mine.add(e);
				}
			}
			o.add("messages", mine);
			out.complete(o);
		});
	}

	/** The latest chat sent at or before the given tick. */
	private static int owner(int tick) {
		int owner = -1;
		for (int[] send : CHAT_SENDS) {
			if (send[1] <= tick) {
				owner = send[0];
			}
		}
		return owner;
	}

	private static JsonObject log(JsonObject req) throws Exception {
		int lines = req.has("lines") ? need(req, "lines").getAsInt() : 50;
		int maxLength = req.has("maxLineLength") ? req.get("maxLineLength").getAsInt() : 0;
		Pattern filter = req.has("filter") ? Pattern.compile(need(req, "filter").getAsString()) : null;
		Path file = FabricLoader.getInstance().getGameDir().resolve("logs").resolve("latest.log");
		Deque<String> tail = new ArrayDeque<>();
		for (String line : Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8)) {
			if (filter != null && !filter.matcher(line).find()) {
				continue;
			}
			if (maxLength > 0 && line.length() > maxLength) {
				line = line.substring(0, maxLength) + "... [+" + (line.length() - maxLength) + " chars]";
			}
			tail.addLast(line);
			if (tail.size() > lines) {
				tail.removeFirst();
			}
		}
		JsonObject o = new JsonObject();
		o.addProperty("log", String.join("\n", tail));
		return o;
	}

	// ------------------------------------------------------------- screens

	private static JsonObject screenInfo(Minecraft client) {
		Screen screen = client.screen;
		JsonObject o = new JsonObject();
		if (screen == null) {
			o.addProperty("screen", (String) null);
			return o;
		}
		o.addProperty("screen", screen.getClass().getSimpleName());
		o.addProperty("title", screen.getTitle().getString());
		o.addProperty("guiWidth", screen.width);
		o.addProperty("guiHeight", screen.height);

		JsonArray widgets = new JsonArray();
		List<GuiEventListener> found = widgetsOf(screen);
		for (int i = 0; i < found.size(); i++) {
			GuiEventListener w = found.get(i);
			ScreenRectangle r = rect(w);
			JsonObject j = new JsonObject();
			j.addProperty("index", i);
			j.addProperty("type", w.getClass().getSimpleName());
			j.addProperty("label", label(w));
			j.addProperty("x", r.left());
			j.addProperty("y", r.top());
			j.addProperty("width", r.width());
			j.addProperty("height", r.height());
			j.addProperty("centerX", r.left() + r.width() / 2);
			j.addProperty("centerY", r.top() + r.height() / 2);
			j.addProperty("active", !(w instanceof AbstractWidget aw) || aw.active);
			j.addProperty("focused", w.isFocused());
			if (w instanceof EditBox box) {
				j.addProperty("value", box.getValue());
			}
			widgets.add(j);
		}
		o.add("widgets", widgets);

		if (screen instanceof AbstractContainerScreen<?> container) {
			try {
				int left = intField(container, "leftPos");
				int top = intField(container, "topPos");
				JsonArray slots = new JsonArray();
				for (Slot slot : container.getMenu().slots) {
					JsonObject j = new JsonObject();
					j.addProperty("slot", slot.index);
					j.addProperty("centerX", left + slot.x + 8);
					j.addProperty("centerY", top + slot.y + 8);
					ItemStack stack = slot.getItem();
					if (!stack.isEmpty()) {
						j.addProperty("item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
						j.addProperty("count", stack.getCount());
					}
					slots.add(j);
				}
				o.add("slots", slots);
			} catch (ReflectiveOperationException e) {
				o.addProperty("slotsError", e.toString());
			}
		}
		return o;
	}

	private static int intField(Object target, String name) throws ReflectiveOperationException {
		Field field = AbstractContainerScreen.class.getDeclaredField(name);
		field.setAccessible(true);
		return field.getInt(target);
	}

	/** All clickable things on the screen, flattened; list entries are only included when visible. */
	private static List<GuiEventListener> widgetsOf(Screen screen) {
		List<GuiEventListener> result = new ArrayList<>();
		for (GuiEventListener child : screen.children()) {
			collect(child, result, null);
		}
		return result;
	}

	private static void collect(GuiEventListener node, List<GuiEventListener> out, ScreenRectangle clip) {
		if (node instanceof AbstractWidget widget && !widget.visible) {
			return;
		}
		if (node instanceof ContainerEventHandler container && !(node instanceof EditBox)) {
			ScreenRectangle inner = node instanceof AbstractSelectionList<?> ? rect(node) : clip;
			for (GuiEventListener child : container.children()) {
				collect(child, out, inner);
			}
			return;
		}
		ScreenRectangle r = rect(node);
		if (r.width() <= 0 || r.height() <= 0) {
			return;
		}
		if (clip != null && !clip.intersects(r)) {
			return;
		}
		out.add(node);
	}

	private static ScreenRectangle rect(GuiEventListener node) {
		if (node instanceof AbstractWidget w) {
			return new ScreenRectangle(w.getX(), w.getY(), w.getWidth(), w.getHeight());
		}
		if (node instanceof LayoutElement e) {
			return new ScreenRectangle(e.getX(), e.getY(), e.getWidth(), e.getHeight());
		}
		return node.getRectangle();
	}

	private static String label(GuiEventListener node) {
		if (node instanceof AbstractWidget w) {
			String message = w.getMessage().getString();
			if (!message.isEmpty()) {
				return message;
			}
		}
		if (node instanceof WorldSelectionList.WorldListEntry entry) {
			return entry.getLevelName();
		}
		try {
			Object narration = node.getClass().getMethod("getNarration").invoke(node);
			if (narration instanceof net.minecraft.network.chat.Component c) {
				return c.getString();
			}
		} catch (ReflectiveOperationException ignored) {
			// no narration; fall through
		}
		return "";
	}

	/** Clicks a widget found by label (case-insensitive; exact match preferred) or by index from get_screen. */
	private static void clickWidget(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		if (client.screen == null) {
			throw new IllegalStateException("no screen open");
		}
		List<GuiEventListener> found = widgetsOf(client.screen);
		GuiEventListener target = null;
		if (req.has("index")) {
			int index = need(req, "index").getAsInt();
			if (index < 0 || index >= found.size()) {
				throw new IllegalArgumentException("no widget with index " + index);
			}
			target = found.get(index);
		} else {
			String wanted = need(req, "label").getAsString().toLowerCase();
			for (GuiEventListener w : found) {
				if (label(w).toLowerCase().equals(wanted)) {
					target = w;
					break;
				}
			}
			if (target == null) {
				for (GuiEventListener w : found) {
					if (label(w).toLowerCase().contains(wanted)) {
						target = w;
						break;
					}
				}
			}
			if (target == null) {
				throw new IllegalArgumentException("no widget labelled \"" + wanted + "\"");
			}
		}
		ScreenRectangle r = rect(target);
		int button = req.has("button") ? need(req, "button").getAsInt() : 0;
		mouseAt(client, r.left() + r.width() / 2.0, r.top() + r.height() / 2.0, true, button, 0, out);
	}

	// -------------------------------------------------------------- batch

	/** Step futures of batches that have not finished yet, so they can be cancelled. */
	private static final List<List<CompletableFuture<JsonObject>>> ACTIVE_BATCHES = new ArrayList<>();

	/** Fails every unfinished step of every running batch; their delayed tasks then do nothing. */
	private static int cancelBatches() {
		int cancelled = 0;
		for (List<CompletableFuture<JsonObject>> steps : new ArrayList<>(ACTIVE_BATCHES)) {
			boolean any = false;
			for (CompletableFuture<JsonObject> f : steps) {
				any |= f.complete(error(new IllegalStateException("cancelled")));
			}
			if (any) {
				cancelled++;
			}
		}
		return cancelled;
	}

	/**
	 * Runs several actions. Each step may have "delay": ticks after the previous step (default 0,
	 * i.e. the same tick). Resolves with one result per step once all of them are done; each result
	 * carries the game "tick" at which the step finished. Unless "cancelPrevious" is false, batches
	 * that are still running (e.g. abandoned by an interrupted call) are cancelled first.
	 */
	private static void batch(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		if (!req.has("cancelPrevious") || req.get("cancelPrevious").getAsBoolean()) {
			cancelBatches();
		}
		List<CompletableFuture<JsonObject>> futures = new ArrayList<>();
		ACTIVE_BATCHES.add(futures);
		int offset = 0;
		int index = 0;
		for (JsonElement element : need(req, "steps").getAsJsonArray()) {
			int stepNumber = index++;
			JsonObject step = element.getAsJsonObject();
			offset += step.has("delay") ? need(step, "delay").getAsInt() : 0;
			if (step.has("action") && step.get("action").getAsString().equals("wait")) {
				// A wait step spaces out the steps after it, like a delay on the next step would.
				// It finishes at the end of its wait, so the offset of later steps starts there.
				int ticks = step.has("ticks") ? step.get("ticks").getAsInt() : -1;
				if (ticks >= 0) {
					offset += ticks;
				}
			}
			CompletableFuture<JsonObject> future = new CompletableFuture<>();
			futures.add(future);
			future.thenAccept(result -> {
				if (!result.has("tick")) {
					result.addProperty("tick", tickCount);
				}
			});
			Runnable task = () -> {
				if (future.isDone()) {
					return; // cancelled
				}
				try {
					run(client, step, future);
				} catch (Throwable t) {
					future.complete(error(new IllegalArgumentException(
							"step " + stepNumber + ": " + (t.getMessage() != null ? t.getMessage() : t))));
				}
			};
			if (offset <= 0) {
				task.run();
			} else {
				after(offset, task);
			}
		}
		CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).whenComplete((v, t) -> {
			ACTIVE_BATCHES.remove(futures);
			JsonArray results = new JsonArray();
			for (CompletableFuture<JsonObject> f : futures) {
				results.add(f.isCompletedExceptionally() ? error(new RuntimeException("step failed")) : f.join());
			}
			JsonObject o = new JsonObject();
			o.addProperty("tick", tickCount);
			o.add("results", results);
			out.complete(o);
		});
	}

	// ---------------------------------------------------------- screenshot

	private static void screenshot(Minecraft client, CompletableFuture<JsonObject> out) {
		Screenshot.takeScreenshot(client.getMainRenderTarget(), image -> {
			try (image) {
				Path file = Files.createTempFile("mccontrol", ".png");
				image.writeToFile(file);
				byte[] bytes = Files.readAllBytes(file);
				Files.deleteIfExists(file);
				JsonObject o = new JsonObject();
				o.addProperty("png", Base64.getEncoder().encodeToString(bytes));
				out.complete(o);
			} catch (Throwable t) {
				out.completeExceptionally(t);
			}
		});
	}
}
