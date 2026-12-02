package ch.eneas.flipsmcp;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Dev-only remote control for the client. Listens on 127.0.0.1 only and runs every
 * command on the client thread. Port: system property / env FLIPSMCP_PORT, default 25580.
 */
public class FlipsMcpClient implements ClientModInitializer {
	public static final Logger LOGGER = LoggerFactory.getLogger("flipsmcp");
	private static final Gson GSON = new Gson();

	@Override
	public void onInitializeClient() {
		ClientTickEvents.START_CLIENT_TICK.register(Actions::tick);
		ClientReceiveMessageEvents.GAME.register((message, overlay) ->
				Actions.recordMessage(overlay ? "actionbar" : "game", message.getString()));
		ClientReceiveMessageEvents.CHAT.register((message, signed, sender, params, timestamp) ->
				Actions.recordMessage("chat", message.getString()));

		int port = Integer.parseInt(System.getProperty("flipsmcp.port",
				System.getenv().getOrDefault("FLIPSMCP_PORT", "25580")));
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
			server.setExecutor(Executors.newCachedThreadPool(runnable -> {
				Thread thread = new Thread(runnable, "FlipsMcp Client http");
				thread.setDaemon(true);
				return thread;
			}));
			server.createContext("/command", exchange -> {
				byte[] response;
				int status = 200;
				try {
					JsonObject request = GSON.fromJson(
							new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), JsonObject.class);
					response = GSON.toJson(runOnClientThread(request)).getBytes(StandardCharsets.UTF_8);
				} catch (Throwable t) {
					status = 500;
					JsonObject error = new JsonObject();
					error.addProperty("error", String.valueOf(t.getCause() != null ? t.getCause() : t));
					response = GSON.toJson(error).getBytes(StandardCharsets.UTF_8);
				}
				exchange.getResponseHeaders().add("Content-Type", "application/json");
				exchange.sendResponseHeaders(status, response.length);
				exchange.getResponseBody().write(response);
				exchange.close();
			});
			server.start();
			LOGGER.info("FlipsMcp Client listening on http://127.0.0.1:{}/command", port);
		} catch (IOException e) {
			LOGGER.error("FlipsMcp Client could not start on port {}", port, e);
		}
	}

	private static JsonObject runOnClientThread(JsonObject request) throws Exception {
		Minecraft client = Minecraft.getInstance();
		CompletableFuture<JsonObject> future = new CompletableFuture<>();
		Actions.QUEUE.add(() -> {
			try {
				Actions.run(client, request, future);
			} catch (Throwable t) {
				future.completeExceptionally(t);
			}
		});
		return future.get(120, TimeUnit.SECONDS);
	}
}
