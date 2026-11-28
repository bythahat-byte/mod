package dev.safelogout;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.client.network.PlayerListEntry;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * Posts to a Discord webhook: a ping when someone on the Safe Logout list comes online, a note when
 * they leave, and one status message (edited every minute) showing who on the list is on right now.
 * Works while this game is connected to the server.
 */
final class DiscordNotifier {
	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
	private static final long SETTLE_NANOS = 6_000_000_000L;

	private static ClientPlayNetworkHandler handler;
	private static long connectedAt;
	private static Set<String> known;
	private static long lastStatusAt;
	private static String lastStatusText = "";
	private static int ticks;
	private static boolean wasConnected;

	private DiscordNotifier() {
	}

	static void tick(MinecraftClient client) {
		if (++ticks % 20 != 0) {
			return; // once a second is plenty
		}
		SafeLogout.Config c = SafeLogout.config();
		if (c.discordWebhook == null || c.discordWebhook.isBlank()) {
			return;
		}
		if ("bot".equals(c.discordMode)) {
			botModeTick(client, c);
			return;
		}
		long now = System.nanoTime();
		ClientPlayNetworkHandler h = client.getNetworkHandler();
		if (h == null || client.world == null) {
			if (wasConnected) {
				wasConnected = false;
				known = null;
				updateStatus(c, ":black_circle: " + playerName(client) + " went offline (not watching)", true);
			}
			handler = null;
			return;
		}
		if (h != handler) {
			handler = h;
			connectedAt = now;
			known = null;
		}
		if (now - connectedAt < SETTLE_NANOS) {
			return; // let the Tab list fill in
		}
		wasConnected = true;
		Set<String> online = listedOnline(h, c);
		if (known == null) {
			known = online;
			if (!online.isEmpty()) {
				post(c, "Already online when " + playerName(client) + " joined: **" + String.join(", ", online) + "**", false);
			}
		} else {
			for (String name : online) {
				if (!known.contains(name)) {
					post(c, (c.discordPing == null || c.discordPing.isBlank() ? "" : c.discordPing + " ") + ":red_circle: **" + name + "** just came online", true);
				}
			}
			for (String name : known) {
				if (!online.contains(name)) {
					post(c, ":white_circle: **" + name + "** went offline", false);
				}
			}
			known = online;
		}
		String text = online.isEmpty() ? ":green_circle: **Nobody on the list is online**" : ":red_circle: **Online now:** " + String.join(", ", online);
		text += "\n-# watching from " + playerName(client) + ", updated <t:" + System.currentTimeMillis() / 1000 + ":R>";
		boolean changed = !text.split("\n")[0].equals(lastStatusText.split("\n")[0]);
		if (changed || now - lastStatusAt > 60_000_000_000L) {
			updateStatus(c, text, false);
			lastStatusAt = now;
		}
	}

	// ---------------------------------------------------------------- bot mode

	private static boolean hbOnline;
	private static long hbLastAt;
	private static String hbLastList = "";

	/**
	 * Bot mode: instead of posting alerts itself, keep one message up to date with a small heartbeat
	 * the Discord bot reads ("`SLHB` {json}"), so several accounts can be merged without double pings.
	 */
	private static void botModeTick(MinecraftClient client, SafeLogout.Config c) {
		long now = System.nanoTime();
		ClientPlayNetworkHandler h = client.getNetworkHandler();
		boolean online = h != null && client.world != null;
		if (online && h != handler) {
			handler = h;
			connectedAt = now;
		}
		if (online && now - connectedAt < SETTLE_NANOS) {
			return; // let the Tab list fill in
		}
		String list = online ? String.join(",", listedOnline(h, c)) : "";
		boolean changed = online != hbOnline || !list.equals(hbLastList);
		if (!changed && (!online || now - hbLastAt < 20_000_000_000L)) {
			return; // while online: refresh every 20 s; while offline: nothing to say
		}
		hbOnline = online;
		hbLastList = list;
		hbLastAt = now;
		JsonObject o = new JsonObject();
		o.addProperty("account", playerName(client));
		o.addProperty("online", online);
		o.addProperty("time", System.currentTimeMillis());
		o.addProperty("server", online && client.getCurrentServerEntry() != null ? client.getCurrentServerEntry().address : "");
		JsonArray names = new JsonArray();
		if (online) {
			for (String n : listedOnline(h, c)) {
				names.add(n);
			}
			o.addProperty("players", h.getPlayerList().size());
		}
		o.add("listed", names);
		updateStatus(c, "`SLHB` " + o, true);
	}

	private static String playerName(MinecraftClient client) {
		return client.getSession() != null ? client.getSession().getUsername() : "this player";
	}

	/** Names on the list (spelled as the server shows them) that are in the Tab list. */
	private static Set<String> listedOnline(ClientPlayNetworkHandler h, SafeLogout.Config c) {
		Set<String> found = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
		for (PlayerListEntry entry : h.getPlayerList()) {
			String name = entry.getProfile().name();
			if (name != null && (c.enemies.contains(name) || (c.admins != null && c.admins.contains(name)))) {
				found.add(name);
			}
		}
		return found;
	}

	private static JsonObject body(String content, boolean allowPings) {
		JsonObject o = new JsonObject();
		o.addProperty("content", content);
		o.addProperty("username", "Safe Logout");
		JsonObject mentions = new JsonObject();
		JsonArray parse = new JsonArray();
		if (allowPings) {
			parse.add("users");
			parse.add("roles");
			parse.add("everyone");
		}
		mentions.add("parse", parse);
		o.add("allowed_mentions", mentions);
		return o;
	}

	private static void post(SafeLogout.Config c, String content, boolean ping) {
		send(HttpRequest.newBuilder(URI.create(c.discordWebhook))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body(content, ping).toString())), null);
	}

	/** Edits the status message (or posts it the first time / if it was deleted). */
	private static void updateStatus(SafeLogout.Config c, String content, boolean force) {
		if (!force && content.equals(lastStatusText)) {
			return;
		}
		lastStatusText = content;
		String id = c.discordStatusMessage;
		if (id != null && !id.isBlank()) {
			send(HttpRequest.newBuilder(URI.create(c.discordWebhook + "/messages/" + id))
					.header("Content-Type", "application/json")
					.method("PATCH", HttpRequest.BodyPublishers.ofString(body(content, false).toString())), response -> {
						if (response.statusCode() == 404) {
							c.discordStatusMessage = "";
							postStatus(c, content);
						}
					});
		} else {
			postStatus(c, content);
		}
	}

	private static void postStatus(SafeLogout.Config c, String content) {
		send(HttpRequest.newBuilder(URI.create(c.discordWebhook + "?wait=true"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body(content, false).toString())), response -> {
					if (response.statusCode() / 100 == 2) {
						try {
							String id = JsonParser.parseString(response.body()).getAsJsonObject().get("id").getAsString();
							MinecraftClient.getInstance().execute(() -> {
								c.discordStatusMessage = id;
								SafeLogout.saveConfig();
							});
						} catch (Exception ignored) {
						}
					}
				});
	}

	private static void send(HttpRequest.Builder request, Consumer<HttpResponse<String>> then) {
		HTTP.sendAsync(request.timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString())
				.thenAccept(response -> {
					if (then != null) {
						then.accept(response);
					}
				})
				.exceptionally(t -> null);
	}

	static int test(Consumer<Text> out) {
		SafeLogout.Config c = SafeLogout.config();
		if (c.discordWebhook == null || c.discordWebhook.isBlank()) {
			out.accept(Text.literal("Set a webhook first: /safelogout discord webhook <link>").formatted(Formatting.RED));
			return 0;
		}
		post(c, "Safe Logout test message: alerts are working.", false);
		out.accept(Text.literal("Sent a test message to Discord").formatted(Formatting.GREEN));
		return 1;
	}

	static int status(Consumer<Text> out) {
		SafeLogout.Config c = SafeLogout.config();
		boolean on = c.discordWebhook != null && !c.discordWebhook.isBlank();
		out.accept(Text.literal("Discord alerts: " + (on ? "on" : "off")).formatted(on ? Formatting.GREEN : Formatting.RED));
		out.accept(Text.literal("  mode: " + ("bot".equals(c.discordMode) ? "bot (the Discord bot posts the alerts)" : "full (this game posts the alerts)"))
				.formatted(Formatting.GRAY));
		out.accept(Text.literal("  join alerts start with: " + c.discordPing).formatted(Formatting.GRAY));
		out.accept(Text.literal("  /safelogout discord webhook <link> | mode bot|full | ping <text> | test | off").formatted(Formatting.DARK_GRAY));
		return 1;
	}
}
