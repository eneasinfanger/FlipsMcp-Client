package ch.eneas.mccontrol;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** The commands the bridge can send. Everything here runs on the client thread. */
final class Actions {
	private Actions() {
	}

	private record Delayed(int[] ticksLeft, Runnable task) {
	}

	private static final List<Delayed> DELAYED = new ArrayList<>();

	static void tick(Minecraft client) {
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

	private static void after(int ticks, Runnable task) {
		DELAYED.add(new Delayed(new int[]{Math.max(1, ticks)}, task));
	}

	static void run(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) throws Exception {
		String action = req.get("action").getAsString();
		switch (action) {
			case "state" -> out.complete(state(client));
			case "key" -> key(client, req, out);
			case "mouse" -> mouse(client, req, out);
			case "look" -> look(client, req, out);
			case "select_slot" -> {
				LocalPlayer player = requirePlayer(client);
				player.getInventory().setSelectedSlot(req.get("slot").getAsInt());
				out.complete(ok());
			}
			case "click_slot" -> clickSlot(client, req, out);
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
			case "chat" -> {
				requirePlayer(client);
				String text = req.get("text").getAsString();
				if (text.startsWith("/")) {
					client.player.connection.sendCommand(text.substring(1));
				} else {
					client.player.connection.sendChat(text);
				}
				out.complete(ok());
			}
			case "wait" -> after(req.get("ticks").getAsInt(), () -> out.complete(ok()));
			case "screenshot" -> screenshot(client, out);
			default -> throw new IllegalArgumentException("unknown action: " + action);
		}
	}

	private static JsonObject ok() {
		JsonObject o = new JsonObject();
		o.addProperty("ok", true);
		return o;
	}

	private static LocalPlayer requirePlayer(Minecraft client) {
		if (client.player == null) {
			throw new IllegalStateException("not in a world");
		}
		return client.player;
	}

	private static JsonObject state(Minecraft client) {
		JsonObject o = new JsonObject();
		o.addProperty("inWorld", client.player != null);
		o.addProperty("screen", client.screen == null ? null : client.screen.getClass().getSimpleName());
		if (client.screen != null) {
			o.addProperty("screenTitle", client.screen.getTitle().getString());
		}
		o.addProperty("mouseGrabbed", client.mouseHandler.isMouseGrabbed());
		JsonObject window = new JsonObject();
		window.addProperty("guiWidth", client.getWindow().getGuiScaledWidth());
		window.addProperty("guiHeight", client.getWindow().getGuiScaledHeight());
		o.add("window", window);
		LocalPlayer player = client.player;
		if (player == null) {
			return o;
		}
		JsonObject pos = new JsonObject();
		pos.addProperty("x", player.getX());
		pos.addProperty("y", player.getY());
		pos.addProperty("z", player.getZ());
		o.add("pos", pos);
		o.addProperty("yaw", player.getYRot());
		o.addProperty("pitch", player.getXRot());
		o.addProperty("health", player.getHealth());
		o.addProperty("food", player.getFoodData().getFoodLevel());
		o.addProperty("onGround", player.onGround());
		if (client.hitResult != null) {
			o.addProperty("crosshair", client.hitResult.getType().name());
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

	/**
	 * key: a name like "key.keyboard.r" or "key.mouse.left". mode: tap (default), down or up.
	 * With a screen open, keyboard keys go to the screen; otherwise they go to the key binds,
	 * exactly as a real key press would.
	 */
	private static void key(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		InputConstants.Key key = InputConstants.getKey(req.get("key").getAsString());
		String mode = req.has("mode") ? req.get("mode").getAsString() : "tap";
		int hold = req.has("ticks") ? req.get("ticks").getAsInt() : 2;

		Runnable down = () -> {
			if (client.screen != null && key.getType() == InputConstants.Type.KEYSYM) {
				client.screen.keyPressed(new KeyEvent(key.getValue(), 0, 0));
			} else {
				InputConstants.Key k = key;
				net.minecraft.client.KeyMapping.set(k, true);
				net.minecraft.client.KeyMapping.click(k);
			}
		};
		Runnable up = () -> {
			if (client.screen != null && key.getType() == InputConstants.Type.KEYSYM) {
				client.screen.keyReleased(new KeyEvent(key.getValue(), 0, 0));
			}
			net.minecraft.client.KeyMapping.set(key, false);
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

	/** x/y are GUI-scaled coordinates (see window.guiWidth/guiHeight in state). Only for open screens. */
	private static void mouse(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		Screen screen = client.screen;
		if (screen == null) {
			throw new IllegalStateException("no screen open; use key with key.mouse.left / key.mouse.right in-game");
		}
		double x = req.get("x").getAsDouble();
		double y = req.get("y").getAsDouble();
		String mode = req.has("mode") ? req.get("mode").getAsString() : "click";
		int button = req.has("button") ? req.get("button").getAsInt() : 0;
		MouseButtonEvent event = new MouseButtonEvent(x, y, new MouseButtonInfo(button, 0));

		screen.mouseMoved(x, y);
		if (mode.equals("click")) {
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

	/** yaw/pitch set absolute angles, dyaw/dpitch add to the current ones. */
	private static void look(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		LocalPlayer player = requirePlayer(client);
		float yaw = player.getYRot();
		float pitch = player.getXRot();
		if (req.has("yaw")) yaw = req.get("yaw").getAsFloat();
		if (req.has("pitch")) pitch = req.get("pitch").getAsFloat();
		if (req.has("dyaw")) yaw += req.get("dyaw").getAsFloat();
		if (req.has("dpitch")) pitch += req.get("dpitch").getAsFloat();
		player.setYRot(yaw);
		player.setXRot(Math.max(-90f, Math.min(90f, pitch)));
		out.complete(ok());
	}

	/** type: PICKUP (default), QUICK_MOVE, SWAP, THROW, ... Slot ids are those of the open container menu. */
	private static void clickSlot(Minecraft client, JsonObject req, CompletableFuture<JsonObject> out) {
		LocalPlayer player = requirePlayer(client);
		int slot = req.get("slot").getAsInt();
		int button = req.has("button") ? req.get("button").getAsInt() : 0;
		ContainerInput type = ContainerInput.valueOf(req.has("type") ? req.get("type").getAsString() : "PICKUP");
		client.gameMode.handleContainerInput(player.containerMenu.containerId, slot, button, type, player);
		out.complete(ok());
	}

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
