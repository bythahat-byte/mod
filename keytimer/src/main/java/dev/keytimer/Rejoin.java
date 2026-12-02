package dev.keytimer;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DisconnectedScreen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.gui.screen.multiplayer.ConnectScreen;
import net.minecraft.client.network.ServerAddress;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;

import java.util.Locale;
import java.util.function.Consumer;

/**
 * Keeps a running route going through disconnects:
 * - timed out / lost connection: rejoin after a few seconds;
 * - Safe Logout left because someone came online: rejoin after 30 minutes, leave again if they're still on.
 * Rejoining goes through the server's lobby: select the selector item, right-click, click the server.
 */
final class Rejoin {
	private enum State { IDLE, LOST, WAIT, MANUAL, CONNECTING, LOBBY, MENU, TRANSFER, CHECK }

	private static final long SECOND = 1_000_000_000L;

	private static State state = State.IDLE;
	private static long at;
	/** While the player rejoins by hand: when the automatic rejoin would have happened. */
	private static long savedAt;
	/** True when this rejoin came from Safe Logout: check the list before resuming. */
	private static boolean checkPlayers;
	private static long watchUntil;
	private static boolean safeLogoutPending;
	private static ClientWorld lobbyWorld;
	private static int attempts;
	private static String status = "";
	/** Where you were while the route ran (to tell the server from the lobby after coming back). */
	private static double lastX, lastY, lastZ;
	private static net.minecraft.registry.RegistryKey<net.minecraft.world.World> lastDim;
	private static boolean pauseMenuOpen, lostFromPauseMenu;
	private static int lobbyRetries;
	private static long lostAt, manualSince;

	private Rejoin() {
	}

	static boolean isActive() {
		return state != State.IDLE;
	}

	static void cancel() {
		if (state != State.IDLE) {
			state = State.IDLE;
			KeyTimer.cancelSuspend();
		}
		safeLogoutPending = false;
		watchUntil = 0;
	}

	static void onSafeLogout() {
		if (KeyTimer.isRunning() && KeyTimer.config().rejoin) {
			safeLogoutPending = true;
		}
	}

	/** Key Timer was running and the world went away. */
	static void onLostWorld(MinecraftClient client) {
		if (!KeyTimer.config().rejoin) {
			KeyTimer.stopForGood();
			return;
		}
		KeyTimer.suspend();
		state = State.LOST;
		lostFromPauseMenu = pauseMenuOpen; // you clicked Disconnect yourself
		lostAt = System.nanoTime();
		lobbyRetries = 0;
		at = System.nanoTime() + 6 * SECOND; // give the disconnect screen a moment to appear
	}

	static void tick(MinecraftClient client) {
		if (client.player != null && client.world != null) {
			pauseMenuOpen = client.currentScreen instanceof net.minecraft.client.gui.screen.GameMenuScreen;
			if (state == State.IDLE && KeyTimer.isRunning()) {
				lastX = client.player.getX();
				lastY = client.player.getY();
				lastZ = client.player.getZ();
				lastDim = client.world.getRegistryKey();
			}
		}
		if (state == State.IDLE) {
			// just after resuming: the Tab list can fill in late, so leave if someone on the list shows up
			if (watchUntil != 0 && client.player != null && client.getNetworkHandler() != null) {
				long now = System.nanoTime();
				String who = listedPlayerOnline();
				if (who != null) {
					watchUntil = 0;
					KeyTimer.suspend();
					leaveAgain(client, now, who);
				} else if (now > watchUntil) {
					watchUntil = 0;
				}
			}
			return;
		}
		long now = System.nanoTime();
		if (state != State.WAIT && state != State.LOST && client.getOverlay() != null) {
			at = Math.max(at, now + 3 * SECOND); // a texture pack is loading: wait until it's done, plus a few seconds
			return;
		}
		if (client.currentScreen instanceof net.minecraft.client.gui.screen.ConfirmScreen confirm
				&& (state == State.CONNECTING || state == State.LOBBY || state == State.MENU || state == State.TRANSFER)) {
			pressProceed(confirm); // the "use the server's resource pack?" question
			at = Math.max(at, now + 5 * SECOND);
			return;
		}
		switch (state) {
			case LOST -> {
				if (client.player != null && client.world != null && !safeLogoutPending) {
					// moved to another server without a disconnect screen (e.g. the server restarted and
					// sent you to the lobby): if you're not back where you were, go through the lobby menu
					if (nearLastSpot(client)) {
						arrived(now);
					} else {
						checkPlayers = true;
						lobbyWorld = client.world;
						state = State.LOBBY;
						at = now + 4 * SECOND;
						status = "sent to the lobby; joining the server again";
						KeyTimer.logInfo("Rejoin: " + status);
					}
				} else if (client.currentScreen instanceof DisconnectedScreen screen) {
					Text reason = ((dev.keytimer.mixin.DisconnectedScreenAccessor) screen).keytimer$info().reason();
					if (safeLogoutPending) {
						safeLogoutPending = false;
						checkPlayers = true;
						schedule(KeyTimer.config().safeLogoutWaitMinutes * 60L, "Safe Logout left; checking again in "
								+ KeyTimer.config().safeLogoutWaitMinutes + " min");
					} else if (reason.getString().toLowerCase(Locale.ROOT).contains("banned")) {
						giveUp("banned: " + reason.getString()); // rejoining can't work
					} else {
						// any other way of being disconnected (timeout, kick, restart, ...): come back
						checkPlayers = true;
						long wait = 30; // the proxy can take ~30 s to notice the old connection is gone
						schedule(wait, "disconnected (" + reason.getString() + "); rejoining in " + wait + " s");
					}
				} else if (now > at) {
					if (lostFromPauseMenu) {
						giveUp("you left the server yourself");
					} else if (fullyDisconnected(client)) {
						// gone without a disconnect screen and not from the pause menu: still come back
						checkPlayers = true;
						schedule(20, "lost the server; rejoining in 20 s");
					} else if (now > lostAt + 120 * SECOND) {
						giveUp("never got back into a world");
					}
					// otherwise still connected (moving between servers, loading the texture pack): keep waiting
				}
			}
			case WAIT -> {
				if (client.player != null && client.world != null) {
					// you rejoined yourself: carry on once you're through the lobby and in the server
					lobbyWorld = client.world;
					savedAt = at;
					manualSince = now;
					state = State.MANUAL;
					status = "you rejoined; waiting until you're in the server";
					KeyTimer.say(Text.literal("Key Timer: will carry on from step " + "where it stopped once you're in the server"
							+ (checkPlayers ? " (if no one on your list is online)" : "")).formatted(Formatting.YELLOW));
				} else if (now >= at && fullyDisconnected(client)) {
					connect(client); // only when really off the server, so it never logs in a second time
				}
			}
			case MANUAL -> {
				if (client.player == null || client.world == null) {
					state = State.WAIT; // left again: go back to waiting for the automatic rejoin
					at = Math.max(savedAt, now + 10 * SECOND);
					status = "waiting to rejoin";
				} else if (client.world != lobbyWorld || (now - manualSince > 5 * SECOND && nearLastSpot(client))) {
					arrived(now); // through to the server (or already back where the route was)
				}
			}
			case CONNECTING -> {
				if (client.player != null && client.world != null) {
					lobbyWorld = client.world;
					state = State.LOBBY;
					at = now + 4 * SECOND; // let the lobby load
					status = "in the lobby";
				} else if (client.currentScreen instanceof DisconnectedScreen ds
						&& ((dev.keytimer.mixin.DisconnectedScreenAccessor) ds).keytimer$info().reason().getString().toLowerCase(Locale.ROOT).contains("already connected")) {
					// the proxy still has your old connection: it lets go within a minute, so just wait (not a failed attempt)
					schedule(45, "the server still sees your old connection; trying again in 45 s");
				} else if (client.currentScreen instanceof DisconnectedScreen || now > at) {
					retry("couldn't connect");
				}
			}
			case LOBBY -> {
				if (client.player == null) {
					retry("lost the lobby");
				} else if (client.world != lobbyWorld) {
					arrived(now); // already sent to the server
				} else if (now >= at) {
					int slot = Math.max(1, Math.min(9, KeyTimer.config().lobbyHotbarSlot)) - 1;
					KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(client.options.hotbarKeys[slot].getBoundKeyTranslationKey()));
					state = State.MENU;
					at = now + SECOND / 2;
				}
			}
			case MENU -> {
				if (client.player == null) {
					retry("lost the lobby");
				} else if (client.world != lobbyWorld) {
					arrived(now);
				} else if (client.currentScreen instanceof HandledScreen<?> && !(client.currentScreen instanceof InventoryScreen)) {
					var handler = client.player.currentScreenHandler;
					int menuSlot = KeyTimer.config().lobbyMenuSlot;
					if (menuSlot < handler.slots.size()) {
						client.interactionManager.clickSlot(handler.syncId, menuSlot, 0, SlotActionType.PICKUP, client.player);
					}
					state = State.TRANSFER;
					at = now + 30 * SECOND;
					status = "joining the server";
				} else if (now >= at) {
					client.interactionManager.interactItem(client.player, Hand.MAIN_HAND); // right-click the selector
					at = now + 3 * SECOND; // try again if the menu doesn't open
				}
			}
			case TRANSFER -> {
				if (client.player == null && !(client.currentScreen instanceof ConnectScreen) && client.currentScreen instanceof DisconnectedScreen) {
					retry("kicked while joining");
				} else if (client.world != null && client.world != lobbyWorld) {
					arrived(now);
				} else if (now > at) {
					if (client.currentScreen instanceof HandledScreen<?>) {
						client.player.closeHandledScreen();
					}
					state = State.LOBBY; // open the menu again
					at = now + 2 * SECOND;
				}
			}
			case CHECK -> {
				if (client.player == null) {
					retry("lost the server");
				} else if (checkPlayers && listedPlayerOnline() != null) {
					leaveAgain(client, now, listedPlayerOnline());
				} else if (now >= at && !nearLastSpot(client) && lobbyRetries < 2) {
					// not where the route was: probably still in the lobby (or a different server); use the menu again
					lobbyRetries++;
					lobbyWorld = client.world;
					state = State.LOBBY;
					at = now + 3 * SECOND;
					status = "not back at the route yet; opening the server menu again";
					KeyTimer.logInfo("Rejoin: " + status);
				} else if (now >= at) {
					state = State.IDLE;
					attempts = 0;
					lobbyRetries = 0;
					watchUntil = checkPlayers ? now + 20 * SECOND : 0; // keep an eye on the Tab list a little longer
					checkPlayers = false;
					if (!nearLastSpot(client)) {
						KeyTimer.say(Text.literal("Key Timer: rejoined, but you're not where the route was. Carrying on anyway; /keytimer stop if that's wrong.")
								.formatted(Formatting.YELLOW));
					}
					KeyTimer.resume();
				}
			}
			default -> {
			}
		}
	}

	/** Clicks the first button (Proceed / Yes) on a confirm screen. */
	private static void pressProceed(net.minecraft.client.gui.screen.ConfirmScreen screen) {
		for (net.minecraft.client.gui.Element e : screen.children()) {
			if (e instanceof net.minecraft.client.gui.widget.ButtonWidget button) {
				button.onPress(null);
				return;
			}
		}
	}

	/**
	 * Really off the server: on the disconnect, title or server list screen with no world. While moving
	 * between servers (or loading the texture pack) you're still connected, and joining again then
	 * gives "you are already connected".
	 */
	private static boolean fullyDisconnected(MinecraftClient client) {
		return client.world == null && client.player == null
				&& (client.currentScreen instanceof DisconnectedScreen || client.currentScreen instanceof TitleScreen
						|| client.currentScreen instanceof net.minecraft.client.gui.screen.multiplayer.MultiplayerScreen);
	}

	/** Same dimension and within 48 blocks of where the route was running. */
	private static boolean nearLastSpot(MinecraftClient client) {
		if (lastDim == null || client.player == null || client.world == null) {
			return true; // nothing to compare with
		}
		if (!client.world.getRegistryKey().equals(lastDim)) {
			return false;
		}
		double dx = client.player.getX() - lastX, dy = client.player.getY() - lastY, dz = client.player.getZ() - lastZ;
		return dx * dx + dy * dy + dz * dz < 48 * 48;
	}

	private static void arrived(long now) {
		state = State.CHECK;
		at = now + 5 * SECOND; // let the Tab list fill in and the world load
		status = "in the server";
	}

	private static void schedule(long seconds, String why) {
		state = State.WAIT;
		at = System.nanoTime() + seconds * SECOND;
		status = why;
		dev.keytimer.KeyTimer.logInfo("Rejoin: " + why);
	}

	private static void retry(String why) {
		attempts++;
		long wait = Math.min(300, 15L * attempts); // 15 s, 30 s, ... up to 5 min
		schedule(wait, why + "; trying again in " + wait + " s");
	}

	private static void giveUp(String why) {
		state = State.IDLE;
		KeyTimer.stopForGood();
		dev.keytimer.KeyTimer.logInfo("Rejoin: not rejoining (" + why + ")");
	}

	private static void connect(MinecraftClient client) {
		if (!fullyDisconnected(client) || client.getNetworkHandler() != null) {
			at = System.nanoTime() + 5 * SECOND; // still connected somewhere: never open a second connection
			return;
		}
		String address = KeyTimer.config().rejoinServer;
		ServerInfo info = new ServerInfo("Key Timer rejoin", address, ServerInfo.ServerType.OTHER);
		info.setResourcePackPolicy(ServerInfo.ResourcePackPolicy.ENABLED); // accept the server's texture pack without asking
		state = State.CONNECTING;
		at = System.nanoTime() + 40 * SECOND;
		status = "connecting to " + address;
		ConnectScreen.connect(new TitleScreen(), client, ServerAddress.parse(address), info, false, null);
	}

	/** Timeouts and dropped connections, not kicks with a message from the server. */
	private static boolean isConnectionProblem(Text reason) {
		if (reason.getContent() instanceof net.minecraft.text.TranslatableTextContent t) {
			String key = t.getKey();
			if (key.equals("disconnect.timeout") || key.equals("disconnect.endOfStream") || key.equals("disconnect.genericReason")
					|| key.equals("disconnect.lost") || key.startsWith("multiplayer.disconnect.server_shutdown")) {
				return true;
			}
		}
		String s = reason.getString().toLowerCase(Locale.ROOT);
		return s.contains("timed out") || s.contains("timeout") || s.contains("connection reset") || s.contains("end of stream")
				|| s.contains("internal exception") || s.contains("connection lost") || s.contains("lost connection");
	}

	/** Asks Safe Logout (if installed) whether anyone on its list is online. */
	private static void leaveAgain(MinecraftClient client, long now, String who) {
		KeyTimer.say(Text.literal("Key Timer: " + who + " (on your Safe Logout list) is online, leaving again for "
				+ KeyTimer.config().safeLogoutWaitMinutes + " min").formatted(Formatting.YELLOW));
		KeyTimer.logInfo("Rejoin: " + who + " is online, leaving again");
		safeLogoutPending = true;
		state = State.LOST;
		at = now + 10 * SECOND;
		client.getNetworkHandler().getConnection().disconnect(Text.literal("Key Timer: " + who + " is online."));
	}

	/**
	 * The first player on Safe Logout's list who is in the Tab list right now, or null. Reads Safe
	 * Logout's saved list straight from config/safelogout.json, so it works with any version of it.
	 */
	private static String listedPlayerOnline() {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client.getNetworkHandler() == null) {
			return null;
		}
		java.util.Set<String> listed = new java.util.HashSet<>();
		try {
			java.nio.file.Path file = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("safelogout.json");
			com.google.gson.JsonObject json = com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(file)).getAsJsonObject();
			if (json.has("enabled") && !json.get("enabled").getAsBoolean()) {
				return null; // Safe Logout is switched off
			}
			for (String key : new String[] {"enemies", "admins"}) {
				if (json.has(key)) {
					for (com.google.gson.JsonElement e : json.getAsJsonArray(key)) {
						listed.add(e.getAsString().toLowerCase(Locale.ROOT));
					}
				}
			}
		} catch (Throwable t) {
			return null; // no Safe Logout list
		}
		for (net.minecraft.client.network.PlayerListEntry entry : client.getNetworkHandler().getPlayerList()) {
			String name = entry.getProfile().name();
			if (name != null && listed.contains(name.toLowerCase(Locale.ROOT))) {
				return name;
			}
		}
		return null;
	}

	/** "/keytimer resume": you're in the right place, carry on now (e.g. joined straight into the server). */
	static boolean forceResume() {
		if (state == State.IDLE && !KeyTimer.isSuspended()) {
			return false;
		}
		checkPlayers = false; // you asked to carry on: don't check the Safe Logout list
		watchUntil = 0;
		lobbyRetries = 2; // and don't second-guess where you are
		safeLogoutPending = false;
		arrived(System.nanoTime());
		return true;
	}

	static int status(Consumer<Text> out) {
		KeyTimer.Config c = KeyTimer.config();
		out.accept(Text.literal("Auto-rejoin: " + (c.rejoin ? "on" : "off")).formatted(c.rejoin ? Formatting.GREEN : Formatting.RED));
		out.accept(Text.literal("  server " + c.rejoinServer + ", lobby hotbar slot " + c.lobbyHotbarSlot + ", menu slot " + c.lobbyMenuSlot
				+ ", Safe Logout wait " + c.safeLogoutWaitMinutes + " min").formatted(Formatting.GRAY));
		if (state != State.IDLE) {
			long left = Math.max(0, (at - System.nanoTime()) / SECOND);
			out.accept(Text.literal("  now: " + status + (state == State.WAIT ? " (" + left / 60 + "m " + left % 60 + "s left)" : ""))
					.formatted(Formatting.YELLOW));
		}
		out.accept(Text.literal("  /keytimer rejoin on|off|cancel|server <address>|hotbar <1-9>|menuslot <n>|wait <minutes>   /keytimer resume").formatted(Formatting.DARK_GRAY));
		return 1;
	}
}
