package dev.blacksmith;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * The crafting bot ("/smithtable", also "/craftbot") for the smithing table, the crafting table, or any other block
 * with a menu. It learns by watching: "/smithtable learn [name]", right-click the block and make one item by hand,
 * then "/smithtable learn stop". "/smithtable start [name] [count]" then does the same clicks again and again.
 *
 * Items are found by what they are, not by where they sat in your inventory, and things you click in a menu (the
 * result, a choice in a menu that pops up after it) are found by their name. When a click opens another menu (the
 * "Crafting" menu where you pick which helm to make), the clicks after it wait for that menu to open.
 */
public final class SmithTable {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Random RNG = new Random();

	/** One click you made in a menu. */
	static final class Step {
		int slot, button;
		String type;
		/** Whether the slot is in the block's part of the menu (else it's your inventory). */
		boolean table;
		/** What was on the cursor and in the slot before the click ("" = nothing). */
		String cursorKey = "", slotKey = "";
		String slotName = "";
		/** Which menu it was in: 0 = the one the block opens, 1 = the next one that popped up, and so on. */
		int screen;
		String title = "";
		/** How many slots the menu had (not counting your inventory). */
		int size;
	}

	static final class Recipe {
		int[] table;
		List<Step> steps = new ArrayList<>();
	}

	static final class Config {
		Map<String, Recipe> recipes = new LinkedHashMap<>();
		String last = "default";
		int clickDelay = 20;
		// older single-recipe config
		int[] table;
		List<Step> steps;
	}

	private static Config config = new Config();
	private static Path file;
	private static boolean learning, debug, clicking;
	private static String learnName = "default";
	private static Recipe learnRecipe;
	private static int learnScreen, learnSyncId = -1;

	private static boolean running;
	private static Recipe cur;
	private static String curName;
	private static int stepIdx, wait, waited, made, batch, openTries;
	/** The menu (sync id) the previous step clicked in, and which recipe menu that was. */
	private static int lastSync = -1, lastScreen = -1;

	static void init() {
		file = FabricLoader.getInstance().getConfigDir().resolve("smithtable.json");
		load();
		ClientTickEvents.END_CLIENT_TICK.register(SmithTable::tick);
		UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
			if (world.isClient() && learning && hand == Hand.MAIN_HAND) {
				learnRecipe.table = new int[] {hit.getBlockPos().getX(), hit.getBlockPos().getY(), hit.getBlockPos().getZ()};
				learnRecipe.steps.clear();
				learnScreen = -1;
				learnSyncId = -1;
				say("Block at " + hit.getBlockPos().toShortString() + " for \"" + learnName + "\". Now make one item by hand.", Formatting.AQUA);
			}
			return ActionResult.PASS;
		});
		ClientCommandRegistrationCallback.EVENT.register((d, access) -> {
			LiteralCommandNode<FabricClientCommandSource> node = d.register(literal("smithtable")
					.executes(ctx -> status())
					.then(literal("status").executes(ctx -> status()))
					.then(literal("list").executes(ctx -> status()))
					.then(literal("start").executes(ctx -> start(config.last, 0))
							.then(argument("count", IntegerArgumentType.integer(1, 10000))
									.executes(ctx -> start(config.last, IntegerArgumentType.getInteger(ctx, "count"))))
							.then(argument("name", StringArgumentType.word()).executes(ctx -> start(StringArgumentType.getString(ctx, "name"), 0))
									.then(argument("count", IntegerArgumentType.integer(1, 10000))
											.executes(ctx -> start(StringArgumentType.getString(ctx, "name"), IntegerArgumentType.getInteger(ctx, "count"))))))
					.then(literal("stop").executes(ctx -> {
						stop("Stopped.");
						return 1;
					}))
					.then(literal("forget").then(argument("name", StringArgumentType.word()).executes(ctx -> {
						String n = StringArgumentType.getString(ctx, "name");
						say(config.recipes.remove(n) != null ? "Forgot \"" + n + "\"." : "No recipe called \"" + n + "\".", Formatting.YELLOW);
						save();
						return 1;
					})))
					.then(literal("debug").executes(ctx -> {
						debug = !debug;
						say("Debug messages " + (debug ? "on" : "off") + ".", Formatting.YELLOW);
						return 1;
					}))
					.then(literal("delay").then(argument("ticks", IntegerArgumentType.integer(2, 100)).executes(ctx -> {
						config.clickDelay = IntegerArgumentType.getInteger(ctx, "ticks");
						save();
						say("Clicks are now " + config.clickDelay + " ticks apart (20 = 1 second).", Formatting.YELLOW);
						return 1;
					})))
					.then(literal("learn").executes(ctx -> learn("default"))
							.then(literal("stop").executes(ctx -> learnStop()))
							.then(argument("name", StringArgumentType.word()).executes(ctx -> learn(StringArgumentType.getString(ctx, "name"))))));
			d.register(literal("craftbot").redirect(node));
		});
	}

	// ===================================================================== learning

	static int learn(String name) {
		running = false;
		learning = true;
		learnName = name;
		learnRecipe = new Recipe();
		learnScreen = -1;
		learnSyncId = -1;
		say("Learning \"" + name + "\": right-click the table, put the items in, click the result, pick from any menu that pops up,"
				+ " and take the item out if it doesn't go to your inventory by itself. Then /smithtable learn stop.", Formatting.AQUA);
		return 1;
	}

	static int learnStop() {
		learning = false;
		if (learnRecipe == null || learnRecipe.steps.isEmpty() || learnRecipe.table == null) {
			say("Nothing was recorded (right-click the table first, then click in its menu). Kept the old recipe.", Formatting.YELLOW);
			return 0;
		}
		config.recipes.put(learnName, learnRecipe);
		config.last = learnName;
		save();
		say("Learned \"" + learnName + "\": " + learnRecipe.steps.size() + " clicks in " + (learnScreen + 1) + " menu" + (learnScreen > 0 ? "s" : "") + ":", Formatting.GREEN);
		list(learnRecipe);
		say("/smithtable start " + (learnName.equals("default") ? "" : learnName + " ") + "[count] to make more.", Formatting.GREEN);
		return 1;
	}

	/** Called for every slot click (from the mixin), before it happens. */
	public static void onClickSlot(int syncId, int slot, int button, SlotActionType type) {
		if (!learning || clicking || learnRecipe == null || learnRecipe.table == null) {
			return;
		}
		MinecraftClient c = MinecraftClient.getInstance();
		if (c.player == null || !(c.currentScreen instanceof HandledScreen<?> hs)) {
			return;
		}
		ScreenHandler h = hs.getScreenHandler();
		if (h.syncId != syncId || h.slots.size() <= 36) {
			return;
		}
		if (syncId != learnSyncId) {
			learnSyncId = syncId;
			learnScreen++; // a new menu opened
			if (learnScreen > 0) {
				say("Next menu: \"" + hs.getTitle().getString() + "\"", Formatting.AQUA);
			}
		}
		Step s = new Step();
		s.slot = slot;
		s.button = button;
		s.type = type.name();
		int size = h.slots.size() - 36;
		s.table = slot >= 0 && slot < size;
		s.cursorKey = key(h.getCursorStack());
		ItemStack in = slot >= 0 && slot < h.slots.size() ? h.getSlot(slot).getStack() : ItemStack.EMPTY;
		s.slotKey = key(in);
		s.slotName = Blacksmith.name(in);
		s.screen = learnScreen;
		s.title = hs.getTitle().getString();
		s.size = size;
		learnRecipe.steps.add(s);
		if (debug) {
			say("recorded: " + describe(s), Formatting.DARK_GRAY);
		}
	}

	static String key(ItemStack s) {
		return s == null || s.isEmpty() ? "" : Registries.ITEM.getId(s.getItem()) + "|" + Blacksmith.name(s);
	}

	static String nameOf(String key) {
		int i = key.indexOf('|');
		return key.isEmpty() ? "nothing" : i >= 0 ? key.substring(i + 1) : key;
	}

	static String describe(Step s) {
		String click = "QUICK_MOVE".equals(s.type) ? "shift-click" : "QUICK_CRAFT".equals(s.type) ? "drag" : s.button == 1 ? "right-click" : "click";
		String where = s.screen > 0 ? " [menu " + (s.screen + 1) + (s.title.isEmpty() ? "" : " \"" + s.title + "\"") + "]" : "";
		if (s.slot < 0) {
			return click + " (outside / drag start or end)" + where;
		}
		if (!s.table) {
			return click + " " + (s.cursorKey.isEmpty() ? "your " + nameOf(s.slotKey) : "your inventory (putting back " + nameOf(s.cursorKey) + ")") + where;
		}
		if (!s.cursorKey.isEmpty()) {
			return click + " slot " + s.slot + " with " + nameOf(s.cursorKey) + where;
		}
		return click + " " + (s.slotKey.isEmpty() ? "slot " + s.slot : "\"" + nameOf(s.slotKey) + "\" (slot " + s.slot + ")") + where;
	}

	static void list(Recipe r) {
		for (int i = 0; i < r.steps.size(); i++) {
			say("  " + (i + 1) + ". " + describe(r.steps.get(i)), Formatting.GRAY);
		}
	}

	// ===================================================================== running

	static int start(String name, int count) {
		Recipe r = config.recipes.get(name);
		if (r == null || r.table == null || r.steps.isEmpty()) {
			say("No recipe called \"" + name + "\". " + (config.recipes.isEmpty() ? "/smithtable learn first." : "Learned: " + String.join(", ", config.recipes.keySet())), Formatting.RED);
			return 0;
		}
		learning = false;
		running = true;
		cur = r;
		curName = name;
		config.last = name;
		save();
		stepIdx = 0;
		made = 0;
		batch = count;
		wait = 0;
		waited = 0;
		openTries = 0;
		lastSync = -1;
		lastScreen = -1;
		say("Making \"" + name + "\"" + (count > 0 ? " x" + count : "") + ". /smithtable stop to stop.", Formatting.GREEN);
		return 1;
	}

	static void stop(String why) {
		if (running) {
			MinecraftClient c = MinecraftClient.getInstance();
			ScreenHandler h = handler(c);
			if (h != null && !h.getCursorStack().isEmpty()) {
				stow(c, h);
			}
		}
		running = false;
		say(why + (made > 0 ? " Made " + made + "." : ""), Formatting.YELLOW);
	}

	static int status() {
		say("Crafting bot: " + (running ? "making \"" + curName + "\", " + made + (batch > 0 ? " of " + batch : "") + " made" : learning ? "learning \"" + learnName + "\"" : "stopped")
				+ ", " + config.clickDelay + " ticks between clicks", Formatting.GOLD);
		for (Map.Entry<String, Recipe> e : config.recipes.entrySet()) {
			Recipe r = e.getValue();
			say("\"" + e.getKey() + "\"" + (e.getKey().equals(config.last) ? " (last used)" : "") + ": block "
					+ (r.table == null ? "?" : r.table[0] + " " + r.table[1] + " " + r.table[2]) + ", " + r.steps.size() + " clicks", Formatting.WHITE);
			list(r);
		}
		say("/smithtable learn [name] | learn stop | start [name] [count] | stop | forget <name> | delay <ticks> | debug", Formatting.DARK_GRAY);
		return 1;
	}

	static ScreenHandler handler(MinecraftClient c) {
		if (c.currentScreen instanceof HandledScreen<?> hs && hs.getScreenHandler().slots.size() > 36) {
			return hs.getScreenHandler();
		}
		return null;
	}

	static void tick(MinecraftClient c) {
		if (!running || c.player == null) {
			return;
		}
		if (wait > 0) {
			wait--;
			return;
		}
		List<Step> steps = cur.steps;
		ScreenHandler h = handler(c);
		if (stepIdx >= steps.size()) {
			// one made: put back whatever is on the cursor, then go again
			if (h != null && !h.getCursorStack().isEmpty()) {
				if (!stow(c, h)) {
					stop("No room in your inventory.");
					return;
				}
				wait = delay();
				return;
			}
			made++;
			dbg("made " + made);
			if (batch > 0 && made >= batch) {
				stop("Done.");
				return;
			}
			stepIdx = 0;
			lastScreen = -1;
			wait = delay();
			return;
		}
		Step s = steps.get(stepIdx);
		if (s.screen > lastScreen && lastScreen >= 0) {
			// this click is in the next menu: wait for it to open
			if (h == null || h.syncId == lastSync) {
				if (++waited > 100) {
					stop("The next menu (\"" + s.title + "\") didn't open.");
				}
				return;
			}
			lastScreen = s.screen;
			lastSync = h.syncId;
			waited = 0;
			dbg("menu " + (s.screen + 1) + " open: " + c.currentScreen.getTitle().getString());
			wait = delay();
			return;
		}
		if (lastScreen < 0) {
			// start of a round: the block's own menu has to be open
			if (h != null && s.screen == 0 && sameMenu(c, h, s)) {
				lastScreen = 0;
				lastSync = h.syncId;
			} else {
				if (h != null) {
					dbg("closing \"" + c.currentScreen.getTitle().getString() + "\" to reopen the table");
					if (!h.getCursorStack().isEmpty()) {
						stow(c, h);
						wait = delay();
						return;
					}
					c.player.closeHandledScreen();
					wait = 5;
					return;
				}
				if (++openTries > 5) {
					stop("The table won't open (stand next to it).");
					return;
				}
				BlockPos bp = new BlockPos(cur.table[0], cur.table[1], cur.table[2]);
				if (c.player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(bp)) > 25) {
					stop("Too far from the table at " + bp.toShortString() + ".");
					return;
				}
				open(c, bp);
				dbg("opening the table");
				wait = 20;
				return;
			}
			openTries = 0;
		}
		if (h != null && h.syncId != lastSync && sameMenu(c, h, s)) {
			lastSync = h.syncId; // the same menu reopened by the server: carry on
		}
		if (h == null || h.syncId != lastSync) {
			// the menu closed (or changed) in the middle: start the round again
			dbg("the menu closed mid-way, starting over");
			stepIdx = 0;
			lastScreen = -1;
			lastSync = -1;
			wait = delay();
			return;
		}
		int size = h.slots.size() - 36;
		ItemStack cursor = h.getCursorStack();
		int target = s.slot;
		if (!s.table && s.slot >= 0) {
			if (s.cursorKey.isEmpty()) {
				// pick an item up from your inventory: wherever it is now
				if (!"QUICK_MOVE".equals(s.type) && placementsDone(h, stepIdx, s.slotKey)) {
					dbg("step " + (stepIdx + 1) + ": skipped (" + nameOf(s.slotKey) + " is still in the slots)");
					skipPlacements(h, s.slotKey);
					return;
				}
				target = findPlayer(h, s.slotKey);
				if (target < 0) {
					stop("Out of " + nameOf(s.slotKey) + ".");
					return;
				}
				if (!cursor.isEmpty() && !"QUICK_MOVE".equals(s.type)) {
					stow(c, h); // something left over on the cursor from before
					wait = delay();
					return;
				}
			} else {
				// putting things back into your inventory
				if (cursor.isEmpty()) {
					next();
					return;
				}
				target = putBackSlot(h, cursor);
				if (target < 0) {
					stop("No room in your inventory.");
					return;
				}
			}
		} else if (s.table) {
			if (!s.cursorKey.isEmpty()) {
				// putting an item into a slot: not needed if it still has some from last time
				if (!"QUICK_CRAFT".equals(s.type) && key(h.getSlot(s.slot).getStack()).equals(s.cursorKey) && !key(cursor).equals(s.cursorKey)) {
					dbg("step " + (stepIdx + 1) + ": skipped (slot " + s.slot + " still has " + nameOf(s.cursorKey) + ")");
					next();
					wait = 1;
					return;
				}
				if (!key(cursor).equals(s.cursorKey)) {
					if (!cursor.isEmpty()) {
						stow(c, h);
						wait = delay();
						return;
					}
					int from = findPlayer(h, s.cursorKey);
					if (from < 0) {
						stop("Out of " + nameOf(s.cursorKey) + ".");
						return;
					}
					dbg("picking up " + nameOf(s.cursorKey));
					click(c, h, from, 0, SlotActionType.PICKUP);
					wait = delay();
					return;
				}
			} else if (!s.slotKey.isEmpty()) {
				// clicking a result or a choice: find it by name (it can move around)
				target = findTable(h, s.slotKey, s.slot, size);
				if (target < 0) {
					if (++waited < 60) {
						return; // give it a moment to show up
					}
					stop("\"" + nameOf(s.slotKey) + "\" didn't show up. Check the items, or /smithtable learn again.");
					return;
				}
			}
		}
		waited = 0;
		dbg("step " + (stepIdx + 1) + ": " + describe(s) + " -> slot " + target);
		click(c, h, target, s.button, SlotActionType.valueOf(s.type));
		lastSync = h.syncId;
		next();
	}

	/** Whether the open menu looks like the one this click was learned in (same title and size). */
	static boolean sameMenu(MinecraftClient c, ScreenHandler h, Step s) {
		boolean title = s.title.isEmpty() || c.currentScreen.getTitle().getString().equals(s.title);
		boolean size = s.size <= 0 || h.slots.size() - 36 == s.size;
		return title && size;
	}

	/** The placements right after picking this item up all go to slots that still have it: no need to pick it up. */
	static boolean placementsDone(ScreenHandler h, int from, String item) {
		List<Step> steps = cur.steps;
		int size = h.slots.size() - 36;
		boolean any = false;
		for (int j = from + 1; j < steps.size(); j++) {
			Step t = steps.get(j);
			if (!t.cursorKey.equals(item) || t.screen != steps.get(from).screen) {
				break;
			}
			if (t.table && t.slot >= 0 && t.slot < size) {
				if (!key(h.getSlot(t.slot).getStack()).equals(item)) {
					return false;
				}
				any = true;
			} else if (t.slot >= 0) {
				break; // put back into the inventory: end of this item's placements
			}
		}
		return any;
	}

	/** Skips the pick-up step and the placements (and drag start/end) that follow it. */
	static void skipPlacements(ScreenHandler h, String item) {
		List<Step> steps = cur.steps;
		int screen = steps.get(stepIdx).screen;
		stepIdx++;
		while (stepIdx < steps.size()) {
			Step t = steps.get(stepIdx);
			if (!t.cursorKey.equals(item) || t.screen != screen || !t.table && t.slot >= 0) {
				break;
			}
			stepIdx++;
		}
		wait = 1;
	}

	private static void next() {
		stepIdx++;
		wait = delay();
	}

	static int delay() {
		return Math.max(2, config.clickDelay) + RNG.nextInt(5);
	}

	/** A slot in your inventory part holding this item (by id and name). */
	static int findPlayer(ScreenHandler h, String key) {
		int size = h.slots.size() - 36;
		for (int i = size; i < size + 36; i++) {
			if (key(h.getSlot(i).getStack()).equals(key)) {
				return i;
			}
		}
		return -1;
	}

	/** The menu slot holding this item: the learned slot if it's there, else wherever it is now. */
	static int findTable(ScreenHandler h, String key, int pref, int size) {
		if (pref >= 0 && pref < size && key(h.getSlot(pref).getStack()).equals(key)) {
			return pref;
		}
		for (int i = 0; i < size; i++) {
			if (key(h.getSlot(i).getStack()).equals(key)) {
				return i;
			}
		}
		return -1;
	}

	static int putBackSlot(ScreenHandler h, ItemStack cur) {
		int size = h.slots.size() - 36;
		for (int i = size; i < size + 36; i++) {
			ItemStack st = h.getSlot(i).getStack();
			if (ItemStack.areItemsAndComponentsEqual(st, cur) && st.getCount() < st.getMaxCount()) {
				return i;
			}
		}
		for (int i = size; i < size + 36; i++) {
			if (h.getSlot(i).getStack().isEmpty()) {
				return i;
			}
		}
		return -1;
	}

	static boolean stow(MinecraftClient c, ScreenHandler h) {
		int t = putBackSlot(h, h.getCursorStack());
		if (t < 0) {
			return false;
		}
		click(c, h, t, 0, SlotActionType.PICKUP);
		return true;
	}

	static void click(MinecraftClient c, ScreenHandler h, int slot, int button, SlotActionType type) {
		clicking = true;
		try {
			c.interactionManager.clickSlot(h.syncId, slot, button, type, c.player);
		} finally {
			clicking = false;
		}
	}

	static void open(MinecraftClient c, BlockPos bp) {
		ClientPlayerEntity p = c.player;
		Vec3d center = Vec3d.ofCenter(bp);
		Direction side = Direction.getFacing(p.getEyePos().subtract(center));
		Vec3d hit = center.add(side.getOffsetX() * 0.5, side.getOffsetY() * 0.5, side.getOffsetZ() * 0.5);
		c.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(hit, side, bp, false));
		p.swingHand(Hand.MAIN_HAND);
	}

	// ===================================================================== config and chat

	static void load() {
		try {
			if (Files.exists(file)) {
				Config c = GSON.fromJson(Files.readString(file), Config.class);
				if (c != null) {
					config = c;
					if (config.recipes == null) {
						config.recipes = new LinkedHashMap<>();
					}
					if (config.steps != null && !config.steps.isEmpty() && config.table != null) {
						// the old single recipe becomes "default"
						Recipe r = new Recipe();
						r.table = config.table;
						r.steps = config.steps;
						config.recipes.putIfAbsent("default", r);
						config.steps = null;
						config.table = null;
					}
					if (config.last == null) {
						config.last = "default";
					}
				}
			}
		} catch (Exception e) {
			System.err.println("[SmithTable] bad config: " + e);
		}
	}

	static void save() {
		try {
			Files.writeString(file, GSON.toJson(config));
		} catch (Exception e) {
			System.err.println("[SmithTable] can't save config: " + e);
		}
	}

	static void dbg(String m) {
		if (debug) {
			say("[dbg] " + m, Formatting.GRAY);
		}
	}

	static void say(String s, Formatting f) {
		MinecraftClient c = MinecraftClient.getInstance();
		if (c.player != null) {
			c.player.sendMessage(Text.literal("[Crafting] " + s).formatted(f), false);
		}
	}
}
