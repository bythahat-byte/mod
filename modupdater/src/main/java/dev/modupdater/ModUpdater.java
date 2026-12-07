package dev.modupdater;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.HoverEvent;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * Checks the mod jars in a GitHub repository folder against the ones you have installed, and downloads the
 * newer ones into your mods folder. They take effect the next time you start Minecraft.
 */
public class ModUpdater implements ClientModInitializer {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final String SUFFIX = "-1.21.11.jar";

	/** Where the jars come from (config/modupdater.json). */
	static final class Config {
		String repo = "bythahat-byte/mod";
		String branch = "claude/minecraft-clip-mod-uvk8p6";
		String folder = "download";
		boolean checkOnStart = true;
	}

	/** A jar in the repository folder, and the one you have (null if not installed). */
	private record Remote(String id, String file, String sha, String url, Path local, boolean newer) {
	}

	private static Config config = new Config();
	private static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
			.connectTimeout(Duration.ofSeconds(10)).build();
	private static volatile List<Remote> last = List.of();
	private static volatile boolean checked, busy, told;
	private static volatile String status = "";
	private static volatile int updatedThisSession;

	@Override
	public void onInitializeClient() {
		loadConfig();
		if (config.checkOnStart) {
			CompletableFuture.runAsync(() -> {
				try {
					check();
				} catch (Exception e) {
					status = "Couldn't check: " + e.getMessage();
				}
			});
		}
		ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> client.execute(() -> {
			if (told || !checked) {
				return;
			}
			long n = last.stream().filter(r -> r.local() != null && r.newer()).count();
			if (n > 0 && client.player != null) {
				told = true;
				client.player.sendMessage(Text.literal("[Mod Updater] " + n + " mod update" + (n == 1 ? "" : "s") + " available ").formatted(Formatting.AQUA)
						.append(button("[Update all]", "/modupdate all", "Download them now (used after a restart)"))
						.append(Text.literal(" "))
						.append(button("[Show]", "/modupdate", "List what's new")), false);
			}
		}));
		ScreenEvents.AFTER_INIT.register((client, screen, w, h) -> {
			if (!(screen instanceof TitleScreen)) {
				return;
			}
			ButtonWidget b = ButtonWidget.builder(Text.literal(titleLabel()), btn -> {
				if (busy) {
					return;
				}
				btn.setMessage(Text.literal("Updating..."));
				CompletableFuture.runAsync(() -> {
					String msg;
					try {
						if (!checked) {
							check();
						}
						int n = updateAll();
						msg = n == 0 ? "Mods up to date" : "Updated " + n + ": restart";
					} catch (Exception e) {
						msg = "Update failed";
						status = e.getMessage();
					}
					String m = msg;
					client.execute(() -> btn.setMessage(Text.literal(m)));
				});
			}).dimensions(4, 4, 120, 20).tooltip(Tooltip.of(Text.literal("Download newer versions of your mods from " + config.repo
					+ ". They're used the next time you start Minecraft."))).build();
			Screens.getButtons(screen).add(b);
		});
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(literal("modupdate")
				.executes(ctx -> async(ctx.getSource(), () -> {
					check();
					report(ctx.getSource(), false);
				}))
				.then(literal("all").executes(ctx -> async(ctx.getSource(), () -> {
					check();
					int n = updateAll();
					say(ctx.getSource(), n == 0 ? Text.literal("All your mods are up to date").formatted(Formatting.GREEN)
							: Text.literal("Updated " + n + " mod" + (n == 1 ? "" : "s") + ". Restart Minecraft to use the new versions.").formatted(Formatting.GREEN));
				})))
				.then(literal("list").executes(ctx -> async(ctx.getSource(), () -> {
					check();
					report(ctx.getSource(), true);
				})))
				.then(literal("get").then(argument("mod", StringArgumentType.word()).suggests(MOD_NAMES).executes(ctx -> {
					String id = StringArgumentType.getString(ctx, "mod");
					return async(ctx.getSource(), () -> {
						check();
						Remote r = last.stream().filter(x -> x.id().equalsIgnoreCase(id)).findFirst().orElse(null);
						if (r == null) {
							say(ctx.getSource(), Text.literal("No mod called " + id + " in " + config.repo + " (see /modupdate list)").formatted(Formatting.RED));
							return;
						}
						if (r.local() != null && !r.newer()) {
							say(ctx.getSource(), Text.literal(r.id() + " is already up to date").formatted(Formatting.GREEN));
							return;
						}
						Path to = download(r);
						say(ctx.getSource(), Text.literal((r.local() == null ? "Installed " : "Updated ") + r.id() + " (" + to.getFileName()
								+ "). Restart Minecraft to use it.").formatted(Formatting.GREEN));
					});
				})))
				.then(literal("branch").then(argument("name", StringArgumentType.greedyString()).executes(ctx -> {
					config.branch = StringArgumentType.getString(ctx, "name").trim();
					saveConfig();
					checked = false;
					say(ctx.getSource(), Text.literal("Mod Updater now uses branch " + config.branch).formatted(Formatting.GREEN));
					return 1;
				})))));
	}

	private static final SuggestionProvider<FabricClientCommandSource> MOD_NAMES = (ctx, b) -> {
		for (Remote r : last) {
			if (r.id().startsWith(b.getRemaining().toLowerCase())) {
				b.suggest(r.id());
			}
		}
		return b.buildFuture();
	};

	private static String titleLabel() {
		if (!checked) {
			return "Update mods";
		}
		long n = last.stream().filter(r -> r.local() != null && r.newer()).count();
		return n == 0 ? "Mods up to date" : "Update mods (" + n + ")";
	}

	private static MutableText button(String label, String command, String hover) {
		return Text.literal(label).styled(s -> s.withColor(Formatting.GREEN).withUnderline(true)
				.withClickEvent(new ClickEvent.RunCommand(command)).withHoverEvent(new HoverEvent.ShowText(Text.literal(hover))));
	}

	/** Runs the work off the game thread (downloads take a moment) and reports errors in chat. */
	private static int async(FabricClientCommandSource src, ThrowingRunnable work) {
		if (busy) {
			src.sendFeedback(Text.literal("Mod Updater is busy, try again in a moment").formatted(Formatting.YELLOW));
			return 0;
		}
		src.sendFeedback(Text.literal("Checking " + config.repo + "...").formatted(Formatting.GRAY));
		CompletableFuture.runAsync(() -> {
			try {
				work.run();
			} catch (Exception e) {
				say(src, Text.literal("Mod Updater: " + e.getMessage()).formatted(Formatting.RED));
			}
		});
		return 1;
	}

	private interface ThrowingRunnable {
		void run() throws Exception;
	}

	private static void say(FabricClientCommandSource src, Text t) {
		MinecraftClient.getInstance().execute(() -> src.sendFeedback(t));
	}

	private static void report(FabricClientCommandSource src, boolean all) {
		List<Remote> newer = new ArrayList<>(), missing = new ArrayList<>();
		int current = 0;
		for (Remote r : last) {
			if (r.local() == null) {
				missing.add(r);
			} else if (r.newer()) {
				newer.add(r);
			} else {
				current++;
			}
		}
		if (newer.isEmpty()) {
			say(src, Text.literal("All " + current + " of your mods from " + config.repo + " are up to date").formatted(Formatting.GREEN));
		} else {
			MutableText t = Text.literal("Updates: ").formatted(Formatting.AQUA);
			for (Remote r : newer) {
				t.append(button(r.id(), "/modupdate get " + r.id(), "Update just " + r.id())).append(Text.literal(" "));
			}
			t.append(button("[Update all]", "/modupdate all", "Download all of them (used after a restart)"));
			say(src, t);
		}
		if (all && !missing.isEmpty()) {
			MutableText t = Text.literal("Not installed (click to add): ").formatted(Formatting.GRAY);
			for (Remote r : missing) {
				t.append(button(r.id(), "/modupdate get " + r.id(), "Install " + r.id() + " (used after a restart)")).append(Text.literal(" "));
			}
			say(src, t);
		} else if (!missing.isEmpty()) {
			say(src, Text.literal(missing.size() + " more mods you don't have: /modupdate list").formatted(Formatting.GRAY));
		}
	}

	// ---------------------------------------------------------------- GitHub

	/** Lists the jars in the repository folder and compares each with your installed copy. */
	private static synchronized void check() throws Exception {
		busy = true;
		try {
			String api = "https://api.github.com/repos/" + config.repo + "/contents/" + config.folder + "?ref="
					+ java.net.URLEncoder.encode(config.branch, StandardCharsets.UTF_8);
			HttpResponse<String> res = HTTP.send(HttpRequest.newBuilder(URI.create(api)).timeout(Duration.ofSeconds(20))
					.header("Accept", "application/vnd.github+json").header("User-Agent", "mod-updater").GET().build(),
					HttpResponse.BodyHandlers.ofString());
			if (res.statusCode() == 403 || res.statusCode() == 429) {
				throw new Exception("GitHub says too many checks from your connection, try again in a while");
			}
			if (res.statusCode() != 200) {
				throw new Exception("GitHub answered " + res.statusCode() + " (is the repository/branch right?)");
			}
			JsonArray arr = JsonParser.parseString(res.body()).getAsJsonArray();
			List<Remote> out = new ArrayList<>();
			for (JsonElement el : arr) {
				JsonObject o = el.getAsJsonObject();
				String name = o.get("name").getAsString();
				if (!name.endsWith(SUFFIX) || o.get("download_url").isJsonNull()) {
					continue;
				}
				String id = name.substring(0, name.length() - SUFFIX.length());
				String sha = o.get("sha").getAsString();
				Path local = localJar(id, name);
				boolean newer = local != null && !sha.equals(gitSha(local));
				out.add(new Remote(id, name, sha, o.get("download_url").getAsString(), local, newer));
			}
			last = out;
			checked = true;
		} finally {
			busy = false;
		}
	}

	/** Downloads every newer version of a mod you have. Returns how many. */
	private static synchronized int updateAll() throws Exception {
		int n = 0;
		for (Remote r : last) {
			if (r.local() != null && r.newer()) {
				download(r);
				n++;
			}
		}
		updatedThisSession += n;
		if (n > 0) {
			checked = false; // the list is out of date now
		}
		return n;
	}

	/** Downloads one jar over your installed copy (or into the mods folder if you don't have it). */
	private static synchronized Path download(Remote r) throws Exception {
		busy = true;
		try {
			HttpResponse<byte[]> res = HTTP.send(HttpRequest.newBuilder(URI.create(r.url())).timeout(Duration.ofSeconds(60))
					.header("User-Agent", "mod-updater").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
			if (res.statusCode() != 200) {
				throw new Exception("couldn't download " + r.file() + " (" + res.statusCode() + ")");
			}
			byte[] data = res.body();
			if (!r.sha().equals(gitSha(data))) {
				throw new Exception(r.file() + " came down damaged, try again");
			}
			if (data.length < 4 || data[0] != 'P' || data[1] != 'K') {
				throw new Exception(r.file() + " isn't a jar");
			}
			Path mods = FabricLoader.getInstance().getGameDir().resolve("mods");
			Path to = r.local() != null ? r.local() : mods.resolve(r.file());
			Files.createDirectories(to.getParent());
			Path tmp = to.resolveSibling(to.getFileName() + ".download");
			Files.write(tmp, data);
			try {
				Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (Exception e) {
				Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING);
			}
			return to;
		} finally {
			busy = false;
		}
	}

	/** Your installed jar for that mod: found by mod id, else by file name in the mods folder. */
	private static Path localJar(String id, String fileName) {
		Optional<ModContainer> mc = FabricLoader.getInstance().getModContainer(id);
		if (mc.isPresent()) {
			for (Path p : mc.get().getOrigin().getPaths()) {
				if (p.toString().endsWith(".jar") && Files.isRegularFile(p)) {
					return p;
				}
			}
		}
		Path p = FabricLoader.getInstance().getGameDir().resolve("mods").resolve(fileName);
		return Files.isRegularFile(p) ? p : null;
	}

	private static String gitSha(Path p) {
		try {
			return gitSha(Files.readAllBytes(p));
		} catch (Exception e) {
			return "";
		}
	}

	/** The id GitHub gives a file: sha1 of "blob <size>\0" + the bytes. */
	private static String gitSha(byte[] data) throws Exception {
		MessageDigest md = MessageDigest.getInstance("SHA-1");
		md.update(("blob " + data.length + "\0").getBytes(StandardCharsets.UTF_8));
		md.update(data);
		return HexFormat.of().formatHex(md.digest());
	}

	// ---------------------------------------------------------------- config

	private static Path configPath() {
		return FabricLoader.getInstance().getConfigDir().resolve("modupdater.json");
	}

	private static void loadConfig() {
		try {
			Path p = configPath();
			if (Files.exists(p)) {
				Config c = GSON.fromJson(Files.readString(p), Config.class);
				if (c != null) {
					config = c;
				}
			}
			saveConfig();
		} catch (Exception ignored) {
		}
	}

	private static void saveConfig() {
		try {
			Files.writeString(configPath(), GSON.toJson(config));
		} catch (Exception ignored) {
		}
	}
}
