package dev.blacksmith;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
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
import java.util.List;
import java.util.Random;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * The smithing table bot ("/smithtable"). The table is a plugin menu: items go into the grid on the left (the
 * leather), the things you can make show up on the parchment on the right, and you click the one you want.
 *
 * Every recipe is different, so it learns by watching: "/smithtable learn", right-click the table and make one by
 * hand (put the items in the slots you want, click the result), then "/smithtable learn stop". "/smithtable start
 * [count]" then does the same clicks again and again. Items are found by what they are, not by where they sat in
 * your inventory, and the result is found by its name on the parchment.
 */
public final class SmithTable {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Random RNG = new Random();

	/** One click you made in the table menu. */
	static final class Step {
		int slot, button;
		String type;
		/** Whether the slot is in the table part (else it's your inventory). */
		boolean table;
		/** What was on the cursor and in the slot before the click ("" = nothing). */
		String cursorKey = "", slotKey = "";
		String slotName = "";
	}

	static final class Config {
		int[] table;
		List<Step> steps = new ArrayList<>();
		int tableSize;
		int clickDelay = 20;
	}

	private static Config config = new Config();
	private static Path file;
	private static boolean learning, debug, clicking;
	private static final List<Step> recorded = new ArrayList<>();

	private static boolean running;
	private static int stepIdx, wait, waited, made, batch, openTries;

	static void init() {
		file = FabricLoader.getInstance().getConfigDir().resolve("smithtable.json");
		load();
		ClientTickEvents.END_CLIENT_TICK.register(SmithTable::tick);
		UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
			if (world.isClient() && learning && hand == Hand.MAIN_HAND) {
				config.table = new int[] {hit.getBlockPos().getX(), hit.getBlockPos().getY(), hit.getBlockPos().getZ()};
				recorded.clear();
				say("Smithing table at " + hit.getBlockPos().toShortString() + ". Now make one item by hand.", Formatting.AQUA);
			}
			return ActionResult.PASS;
		});
		ClientCommandRegistrationCallback.EVENT.register((d, access) -> d.register(literal("smithtable")
				.executes(ctx -> status())
				.then(literal("status").executes(ctx -> status()))
				.then(literal("start").executes(ctx -> start(0))
						.then(argument("count", IntegerArgumentType.integer(1, 10000)).executes(ctx -> start(IntegerArgumentType.getInteger(ctx, "count")))))
				.then(literal("stop").executes(ctx -> {
					stop("Stopped.");
					return 1;
				}))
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
				.then(literal("learn").executes(ctx -> {
					running = false;
					learning = true;
					recorded.clear();
					say("Learning: right-click the smithing table, put the items in the slots, click the item you want on the right,"
							+ " and take it out if it doesn't go to your inventory by itself. Then /smithtable learn stop.", Formatting.AQUA);
					return 1;
				}).then(literal("stop").executes(ctx -> {
					learning = false;
					if (recorded.isEmpty()) {
						say("Nothing was recorded (no clicks in the table menu). Kept the old recipe.", Formatting.YELLOW);
						return 0;
					}
					config.steps = new ArrayList<>(recorded);
					save();
					say("Learned " + config.steps.size() + " clicks:", Formatting.GREEN);
					for (int i = 0; i < config.steps.size(); i++) {
						say("  " + (i + 1) + ". " + describe(config.steps.get(i)), Formatting.GRAY);
					}
					say("/smithtable start [count] to make more.", Formatting.GREEN);
					return 1;
				})))));
	}

	// ===================================================================== learning

	/** Called for every slot click (from the mixin), before it happens. */
	public static void onClickSlot(int syncId, int slot, int button, SlotActionType type) {
		if (!learning || clicking) {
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
		config.tableSize = size;
		recorded.add(s);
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
		String click = "QUICK_MOVE".equals(s.type) ? "shift-click" : s.button == 1 ? "right-click" : "click";
		if (!s.table) {
			return click + " " + (s.cursorKey.isEmpty() ? "your " + nameOf(s.slotKey) : "your inventory (putting back " + nameOf(s.cursorKey) + ")");
		}
		if (!s.cursorKey.isEmpty()) {
			return click + " table slot " + s.slot + " with " + nameOf(s.cursorKey);
		}
		return click + " " + (s.slotKey.isEmpty() ? "table slot " + s.slot : "\"" + nameOf(s.slotKey) + "\" (table slot " + s.slot + ")");
	}

	// ===================================================================== running

	static int start(int count) {
		if (config.table == null || config.steps.isEmpty()) {
			say("Nothing learned yet: /smithtable learn first.", Formatting.RED);
			return 0;
		}
		learning = false;
		running = true;
		stepIdx = 0;
		made = 0;
		batch = count;
		wait = 0;
		waited = 0;
		openTries = 0;
		say("Started" + (count > 0 ? " (" + count + " to make)" : "") + ". /smithtable stop to stop.", Formatting.GREEN);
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
		say("Smithing table: " + (running ? "running, made " + made + (batch > 0 ? " of " + batch : "") : learning ? "learning" : "stopped")
				+ ", table " + (config.table == null ? "not set" : config.table[0] + " " + config.table[1] + " " + config.table[2])
				+ ", " + config.steps.size() + " clicks learned, " + config.clickDelay + " ticks between clicks", Formatting.GOLD);
		for (int i = 0; i < config.steps.size(); i++) {
			say("  " + (i + 1) + ". " + describe(config.steps.get(i)), Formatting.GRAY);
		}
		say("/smithtable learn | learn stop | start [count] | stop | delay <ticks> | debug", Formatting.DARK_GRAY);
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
		ScreenHandler h = handler(c);
		if (h == null) {
			// open the table
			if (++openTries > 5) {
				stop("The smithing table won't open (stand next to it).");
				return;
			}
			BlockPos bp = new BlockPos(config.table[0], config.table[1], config.table[2]);
			if (c.player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(bp)) > 25) {
				stop("Too far from the smithing table at " + bp.toShortString() + ".");
				return;
			}
			open(c, bp);
			dbg("opening the table");
			wait = 20;
			return;
		}
		openTries = 0;
		if (stepIdx >= config.steps.size()) {
			// one made: put back whatever is on the cursor, then go again
			if (!h.getCursorStack().isEmpty()) {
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
			wait = delay();
			return;
		}
		Step s = config.steps.get(stepIdx);
		int size = h.slots.size() - 36;
		ItemStack cur = h.getCursorStack();
		int target = s.slot;
		if (!s.table && s.slot >= 0) {
			if (s.cursorKey.isEmpty()) {
				// pick an item up from your inventory: wherever it is now
				target = findPlayer(h, s.slotKey, size);
				if (target < 0) {
					stop("Out of " + nameOf(s.slotKey) + ".");
					return;
				}
				if (!cur.isEmpty() && !"QUICK_MOVE".equals(s.type)) {
					stow(c, h); // something left over on the cursor from before
					wait = delay();
					return;
				}
			} else {
				// putting things back into your inventory
				if (cur.isEmpty()) {
					next();
					return;
				}
				target = putBackSlot(h, cur);
				if (target < 0) {
					stop("No room in your inventory.");
					return;
				}
			}
		} else if (s.table) {
			if (!s.cursorKey.isEmpty()) {
				// putting an item into the grid: make sure it's on the cursor
				if (!key(cur).equals(s.cursorKey)) {
					if (!cur.isEmpty()) {
						stow(c, h);
						wait = delay();
						return;
					}
					int from = findPlayer(h, s.cursorKey, size);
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
				// clicking a result: find it by name (it can move around on the parchment)
				target = findTable(h, s.slotKey, s.slot, size);
				if (target < 0) {
					if (++waited < 60) {
						return; // give it a moment to show up
					}
					stop("\"" + nameOf(s.slotKey) + "\" didn't show up on the right. Check the items, or /smithtable learn again.");
					return;
				}
			}
		}
		waited = 0;
		dbg("step " + (stepIdx + 1) + ": " + describe(s) + " -> slot " + target);
		click(c, h, target, s.button, SlotActionType.valueOf(s.type));
		next();
	}

	private static void next() {
		stepIdx++;
		wait = delay();
	}

	static int delay() {
		return Math.max(2, config.clickDelay) + RNG.nextInt(5);
	}

	/** A slot in your inventory part holding this item (by id and name). */
	static int findPlayer(ScreenHandler h, String key, int size) {
		size = h.slots.size() - 36;
		for (int i = size; i < size + 36; i++) {
			if (key(h.getSlot(i).getStack()).equals(key)) {
				return i;
			}
		}
		return -1;
	}

	/** The table slot holding this item: the learned slot if it's there, else wherever it is now. */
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
					if (config.steps == null) {
						config.steps = new ArrayList<>();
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
			c.player.sendMessage(Text.literal("[SmithTable] " + s).formatted(f), false);
		}
	}
}
