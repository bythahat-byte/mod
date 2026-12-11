package dev.cheesebot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.enums.ChestType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * Cheese Bot: runs a cheese-press room on its own.
 *
 * <ol>
 * <li>Takes cow curds from the cow-curd chests and puts them in the cow presses, then the same for sheep.</li>
 * <li>Walks to every press and right-clicks it over and over for a moment with a clock (starts pressing).</li>
 * <li>Waits until the wait time (300 s) has passed since the first clock click.</li>
 * <li>Does the same round with a stick (unlocks the presses).</li>
 * <li>Picks up the cheese lying on the ground around the presses.</li>
 * <li>Puts the cheese in the cheese-cellar chests.</li>
 * </ol>
 *
 * Chests, presses and cellar chests are added by looking at them: /cheese add cowpress, etc.
 */
public final class CheeseBot implements ClientModInitializer {
	// ------------------------------------------------------------------ config

	public static final class Spot {
		public int x, y, z;
		/** Where to aim (the point you were looking at when you added it). */
		public double ax, ay, az;
		/** Found by /cheese scan (not added by hand): skipped quietly when it can't be reached. */
		public boolean auto;
		/** Where to stand to click it (from the scan), if known. */
		public boolean hasStand;
		public double sx, sy, sz;

		Spot() {
		}

		Spot(BlockPos p, Vec3d aim) {
			x = p.getX();
			y = p.getY();
			z = p.getZ();
			ax = aim.x;
			ay = aim.y;
			az = aim.z;
		}

		BlockPos pos() {
			return new BlockPos(x, y, z);
		}

		Vec3d aim() {
			return new Vec3d(ax, ay, az);
		}

		String shortString() {
			return x + " " + y + " " + z;
		}
	}

	public static final class Config {
		public List<Spot> cowChests = new ArrayList<>();
		public List<Spot> sheepChests = new ArrayList<>();
		public List<Spot> cowPresses = new ArrayList<>();
		public List<Spot> sheepPresses = new ArrayList<>();
		public List<Spot> cellar = new ArrayList<>();
		/** Seconds from the first clock click until the stick round for cow presses. */
		public double cowWaitSeconds = 300;
		/** Seconds from the first clock click until the stick round for sheep presses. */
		public double sheepWaitSeconds = 400;
		/** How long to keep right-clicking each press (like the autoclicker on, then off). */
		public double clickSeconds = 1.0;

		// where things are (from the screenshots / videos); /cheese scan looks for them here
		/** Press aisles: you stand in these (feet height aisleY) facing south and click the press in front. */
		public double[] aisleZ = {26050.3, 26052.7, 26054.7, 26056.7};
		public double aisleY = 54;
		public double cowAisleX1 = 113931.5, cowAisleX2 = 113947.7;
		public double sheepAisleX1 = 113922.3, sheepAisleX2 = 113927.7;
		/** Look-down angle when clicking presses from the aisle (degrees). */
		public double pressPitch = 12;
		/** Boxes the curd chests are in: x1 y1 z1 x2 y2 z2. */
		public int[] cowChestBox = {113930, 52, 26059, 113949, 72, 26080};
		public int[] sheepChestBox = {113916, 52, 26059, 113929, 72, 26080};
		/** Bumped when the default boxes change, so old saved boxes get replaced. */
		public int layoutVersion;
		/** Around here, chests with a "cheese cellar" sign on them. */
		public int[] cellarCenter = {113947, 55, 26057};
		public int cellarRadius = 14;
		public String cellarSign = "cheese cellar";
		/** Start over (fill the presses again) after storing the cheese. */
		public boolean loop = false;
		/** Words the item names have to contain (not case sensitive). */
		public String cowWord = "cow";
		public String sheepWord = "sheep";
		public String curdWord = "curd";
		public String cheeseWord = "cheese";
		/** How far away to stand when clicking (blocks from your eyes to the point). */
		public double reach = 4.0;
	}

	static final String[] KINDS = {"cowchest", "sheepchest", "cowpress", "sheeppress", "cellar"};

	static List<Spot> list(String kind) {
		return switch (kind) {
			case "cowchest" -> config.cowChests;
			case "sheepchest" -> config.sheepChests;
			case "cowpress" -> config.cowPresses;
			case "sheeppress" -> config.sheepPresses;
			case "cellar" -> config.cellar;
			default -> null;
		};
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	static Config config = new Config();

	private static Path configPath() {
		return FabricLoader.getInstance().getConfigDir().resolve("cheesebot.json");
	}

	private static void load() {
		try {
			Path p = configPath();
			if (Files.exists(p)) {
				Config c = GSON.fromJson(Files.readString(p), Config.class);
				if (c != null) {
					config = c;
				}
			}
		} catch (Exception e) {
			System.err.println("[Cheese Bot] couldn't read config: " + e);
		}
		if (config.layoutVersion < 3) {
			// the old chest boxes stopped short of the curd walls: use the new ones and look again
			Config d = new Config();
			config.cowChestBox = d.cowChestBox;
			config.sheepChestBox = d.sheepChestBox;
			if (config.cowChests != null) {
				config.cowChests.removeIf(x -> x.auto);
			}
			if (config.sheepChests != null) {
				config.sheepChests.removeIf(x -> x.auto);
			}
			config.layoutVersion = 3;
			save();
		}
		for (String k : KINDS) {
			if (list(k) == null) {
				switch (k) {
					case "cowchest" -> config.cowChests = new ArrayList<>();
					case "sheepchest" -> config.sheepChests = new ArrayList<>();
					case "cowpress" -> config.cowPresses = new ArrayList<>();
					case "sheeppress" -> config.sheepPresses = new ArrayList<>();
					default -> config.cellar = new ArrayList<>();
				}
			}
		}
	}

	private static void save() {
		try {
			Files.writeString(configPath(), GSON.toJson(config));
		} catch (Exception e) {
			System.err.println("[Cheese Bot] couldn't save config: " + e);
		}
	}

	// ------------------------------------------------------------------ state

	enum Phase { IDLE, FILL, CLOCK, WAIT, STICK, COLLECT, DEPOSIT }

	enum Step { PLAN, WALK, AIM, ACT, DONE }

	enum Act { TAKE, PUT, CLICK, STORE, PICKUP }

	static Phase phase = Phase.IDLE;
	static Step step = Step.PLAN;
	static Act act;
	/** Filling: false = cow, true = sheep. */
	static boolean sheepTurn;
	/** The press being filled: stays the same until it's full. */
	static Spot currentPress;
	static Spot target;
	static ItemEntity targetItem;
	static final Set<Spot> fullPresses = new HashSet<>();
	static final Set<Spot> emptyChests = new HashSet<>();
	static final Set<Spot> fullCellar = new HashSet<>();
	static final Set<Spot> skipped = new HashSet<>();
	static final Set<Integer> ignoreItems = new HashSet<>();
	static final Map<Integer, Integer> itemTries = new HashMap<>();
	static List<Spot> route = new ArrayList<>();
	static int routeIndex;
	static long firstClickAt;
	/** Stick rounds: 0 = cow next, 1 = sheep next, 2 = both done. */
	static int stickStage;
	static boolean collectAfterDeposit;
	static int ticks, tries, clicksLeft, replans, phaseTicks, noItemTicks;
	static int[] work = new int[8];

	// path
	static final List<double[]> path = new ArrayList<>(); // x, y, z (feet, block centre)
	static int pathIndex;
	static double bestDist;
	static int bestTick, walkTicks, strafeTicks;
	static Vec3d aimPoint;

	@Override
	public void onInitializeClient() {
		load();
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(commands()));
		ClientTickEvents.END_CLIENT_TICK.register(CheeseBot::tick);
		ClientPlayConnectionEvents.DISCONNECT.register((h, c) -> stop(null, false));
	}

	// ------------------------------------------------------------------ messages

	static void say(Text t) {
		MinecraftClient c = MinecraftClient.getInstance();
		if (c.player != null) {
			c.player.sendMessage(Text.literal("[Cheese Bot] ").formatted(Formatting.GOLD).append(t), false);
		}
	}

	static void say(String s, Formatting f) {
		say(Text.literal(s).formatted(f));
	}

	static void bar(String s) {
		MinecraftClient c = MinecraftClient.getInstance();
		if (c.player != null) {
			c.player.sendMessage(Text.literal("Cheese Bot: " + s).formatted(Formatting.GOLD), true);
		}
	}

	// ------------------------------------------------------------------ commands

	private static LiteralArgumentBuilder<FabricClientCommandSource> commands() {
		LiteralArgumentBuilder<FabricClientCommandSource> root = literal("cheese").executes(ctx -> help());
		LiteralArgumentBuilder<FabricClientCommandSource> add = literal("add");
		LiteralArgumentBuilder<FabricClientCommandSource> fill = literal("fill");
		LiteralArgumentBuilder<FabricClientCommandSource> clear = literal("clear").then(literal("all").executes(ctx -> {
			for (String k : KINDS) {
				list(k).clear();
			}
			save();
			say("Cleared everything.", Formatting.YELLOW);
			return 1;
		}));
		for (String k : KINDS) {
			add.then(literal(k).executes(ctx -> addLooked(k)));
			fill.then(literal(k).executes(ctx -> fillBox(k)));
			clear.then(literal(k).executes(ctx -> {
				list(k).clear();
				save();
				say("Cleared every " + k + ".", Formatting.YELLOW);
				return 1;
			}));
		}
		root.then(add).then(fill).then(clear);
		root.then(literal("remove").executes(ctx -> removeLooked()));
		root.then(literal("pos1").executes(ctx -> setPos(true)));
		root.then(literal("pos2").executes(ctx -> setPos(false)));
		root.then(literal("list").executes(ctx -> listAll()));
		root.then(literal("start").executes(ctx -> start(Phase.FILL))
				.then(literal("fill").executes(ctx -> start(Phase.FILL)))
				.then(literal("clock").executes(ctx -> start(Phase.CLOCK)))
				.then(literal("stick").executes(ctx -> start(Phase.STICK)))
				.then(literal("collect").executes(ctx -> start(Phase.COLLECT)))
				.then(literal("deposit").executes(ctx -> start(Phase.DEPOSIT))));
		root.then(literal("timer").executes(ctx -> start(Phase.CLOCK, Mode.TIMER)));
		root.then(literal("only")
				.then(literal("fill").executes(ctx -> start(Phase.FILL, Mode.FILL)))
				.then(literal("clock").executes(ctx -> start(Phase.CLOCK, Mode.CLOCK)))
				.then(literal("stick").executes(ctx -> start(Phase.STICK, Mode.STICK)))
				.then(literal("collect").executes(ctx -> start(Phase.COLLECT, Mode.COLLECT)))
				.then(literal("deposit").executes(ctx -> start(Phase.DEPOSIT, Mode.DEPOSIT))));
		root.then(literal("stop").executes(ctx -> {
			stop("Stopped.", true);
			return 1;
		}));
		root.then(literal("status").executes(ctx -> status()));
		root.then(literal("wait").then(literal("cow").then(argument("seconds", DoubleArgumentType.doubleArg(0, 36000)).executes(ctx -> {
			config.cowWaitSeconds = DoubleArgumentType.getDouble(ctx, "seconds");
			save();
			say("Cow presses get the stick " + fmt(config.cowWaitSeconds) + " s after the first clock click.", Formatting.GREEN);
			return 1;
		}))).then(literal("sheep").then(argument("seconds", DoubleArgumentType.doubleArg(0, 36000)).executes(ctx -> {
			config.sheepWaitSeconds = DoubleArgumentType.getDouble(ctx, "seconds");
			save();
			say("Sheep presses get the stick " + fmt(config.sheepWaitSeconds) + " s after the first clock click.", Formatting.GREEN);
			return 1;
		}))));
		root.then(literal("scan").executes(ctx -> {
			scan(true);
			return 1;
		}));
		root.then(literal("click").then(argument("seconds", DoubleArgumentType.doubleArg(0.05, 30)).executes(ctx -> {
			config.clickSeconds = DoubleArgumentType.getDouble(ctx, "seconds");
			save();
			say("Right-clicks each press for " + fmt(config.clickSeconds) + " s.", Formatting.GREEN);
			return 1;
		})));
		root.then(literal("reach").then(argument("blocks", DoubleArgumentType.doubleArg(1.5, 6)).executes(ctx -> {
			config.reach = DoubleArgumentType.getDouble(ctx, "blocks");
			save();
			say("Clicks from up to " + fmt(config.reach) + " blocks away.", Formatting.GREEN);
			return 1;
		})));
		root.then(literal("loop").then(literal("on").executes(ctx -> setLoop(true))).then(literal("off").executes(ctx -> setLoop(false))));
		LiteralArgumentBuilder<FabricClientCommandSource> word = literal("word");
		for (String w : new String[] {"cow", "sheep", "curd", "cheese"}) {
			word.then(literal(w).then(argument("text", StringArgumentType.greedyString()).executes(ctx -> {
				String t = StringArgumentType.getString(ctx, "text").toLowerCase(Locale.ROOT).trim();
				switch (w) {
					case "cow" -> config.cowWord = t;
					case "sheep" -> config.sheepWord = t;
					case "curd" -> config.curdWord = t;
					default -> config.cheeseWord = t;
				}
				save();
				say("Item names for " + w + " now have to contain \"" + t + "\".", Formatting.GREEN);
				return 1;
			})));
		}
		root.then(word);
		return root;
	}

	static String fmt(double d) {
		return d == Math.floor(d) ? String.valueOf((long) d) : String.format(Locale.ROOT, "%.2f", d);
	}

	private static int setLoop(boolean on) {
		config.loop = on;
		save();
		say(on ? "Will start over after storing the cheese." : "Stops after storing the cheese.", Formatting.GREEN);
		return 1;
	}

	private static int help() {
		say(Text.literal("/cheese start runs it all (it finds the presses and chests by itself the first time; /cheese scan to look again)."
				+ " By hand instead: look at each thing and run /cheese add cowchest | sheepchest | cowpress | sheeppress | cellar"
				+ " (or /cheese pos1 + /cheese pos2 on two corners, look at one press and /cheese fill cowpress to add every block like it in the box)."
				+ " Then /cheese start. Also: list, remove, clear, stop, status, wait <s>, click <s>, loop on|off, start clock|stick|collect|deposit.")
				.formatted(Formatting.YELLOW));
		return 1;
	}

	/** What the crosshair is on: [block pos, aim point], or null. */
	private static Object[] looked() {
		MinecraftClient c = MinecraftClient.getInstance();
		HitResult hit = c.crosshairTarget;
		if (hit instanceof BlockHitResult b && hit.getType() == HitResult.Type.BLOCK) {
			return new Object[] {b.getBlockPos(), b.getPos()};
		}
		if (hit instanceof EntityHitResult e && hit.getType() == HitResult.Type.ENTITY) {
			return new Object[] {BlockPos.ofFloored(e.getPos()), e.getPos()};
		}
		return null;
	}

	private static int addLooked(String kind) {
		Object[] l = looked();
		if (l == null) {
			say("Look at it first (within reach).", Formatting.RED);
			return 0;
		}
		BlockPos p = (BlockPos) l[0];
		List<Spot> li = list(kind);
		for (Spot s : li) {
			if (s.pos().equals(p)) {
				say(kind + " at " + p.toShortString() + " is already added.", Formatting.YELLOW);
				return 0;
			}
		}
		li.add(new Spot(p, (Vec3d) l[1]));
		save();
		MinecraftClient c = MinecraftClient.getInstance();
		String name = c.world.getBlockState(p).getBlock().getName().getString();
		say("Added " + kind + " #" + li.size() + " at " + p.toShortString() + " (" + name + ").", Formatting.GREEN);
		return 1;
	}

	private static int removeLooked() {
		Object[] l = looked();
		if (l == null) {
			say("Look at it first.", Formatting.RED);
			return 0;
		}
		BlockPos p = (BlockPos) l[0];
		int n = 0;
		for (String k : KINDS) {
			n += list(k).removeIf(s -> s.pos().equals(p)) ? 1 : 0;
		}
		save();
		say(n > 0 ? "Removed " + p.toShortString() + "." : "Nothing added at " + p.toShortString() + ".", n > 0 ? Formatting.GREEN : Formatting.YELLOW);
		return 1;
	}

	static BlockPos pos1, pos2;

	private static int setPos(boolean first) {
		Object[] l = looked();
		BlockPos p = l != null ? (BlockPos) l[0] : MinecraftClient.getInstance().player.getBlockPos();
		if (first) {
			pos1 = p;
		} else {
			pos2 = p;
		}
		say((first ? "pos1" : "pos2") + " = " + p.toShortString(), Formatting.GREEN);
		return 1;
	}

	private static int fillBox(String kind) {
		if (pos1 == null || pos2 == null) {
			say("Set /cheese pos1 and /cheese pos2 first (look at two opposite corners).", Formatting.RED);
			return 0;
		}
		Object[] l = looked();
		if (l == null) {
			say("Look at one of them so I know which block to add.", Formatting.RED);
			return 0;
		}
		MinecraftClient c = MinecraftClient.getInstance();
		ClientWorld w = c.world;
		BlockPos lp = (BlockPos) l[0];
		Block block = w.getBlockState(lp).getBlock();
		Vec3d off = ((Vec3d) l[1]).subtract(lp.getX(), lp.getY(), lp.getZ());
		List<Spot> li = list(kind);
		Set<BlockPos> have = new HashSet<>();
		for (Spot s : li) {
			have.add(s.pos());
		}
		int added = 0;
		for (BlockPos p : BlockPos.iterate(BlockPos.min(pos1, pos2), BlockPos.max(pos1, pos2))) {
			BlockState st = w.getBlockState(p);
			if (st.getBlock() != block || have.contains(p)) {
				continue;
			}
			BlockPos other = otherHalf(st, p);
			if (other != null && have.contains(other)) {
				continue; // the other half of a double chest is already in
			}
			BlockPos ip = p.toImmutable();
			have.add(ip);
			li.add(new Spot(ip, Vec3d.of(ip).add(off)));
			added++;
		}
		save();
		say("Added " + added + " " + block.getName().getString() + " as " + kind + " (now " + li.size() + ").", Formatting.GREEN);
		return 1;
	}

	private static int listAll() {
		for (String k : KINDS) {
			List<Spot> li = list(k);
			StringBuilder sb = new StringBuilder(k + " (" + li.size() + "): ");
			for (int i = 0; i < li.size() && i < 12; i++) {
				sb.append(i == 0 ? "" : ", ").append(li.get(i).shortString());
			}
			if (li.size() > 12) {
				sb.append(", ...");
			}
			say(sb.toString(), li.isEmpty() ? Formatting.GRAY : Formatting.WHITE);
		}
		say("wait cow " + fmt(config.cowWaitSeconds) + " s, sheep " + fmt(config.sheepWaitSeconds) + " s, click " + fmt(config.clickSeconds) + " s, loop " + (config.loop ? "on" : "off"), Formatting.GRAY);
		return 1;
	}

	private static int status() {
		if (phase == Phase.IDLE) {
			say("Not running.", Formatting.GRAY);
		} else {
			String extra = firstClickAt > 0 && stickStage < 2 ? ", " + fmt(Math.max(0, Math.round(stickWait() - (System.currentTimeMillis() - firstClickAt) / 1000.0)))
					+ " s until the " + (stickStage == 0 ? "cow" : "sheep") + " stick round" : "";
			say("Phase " + phase.name().toLowerCase(Locale.ROOT) + (target != null ? ", at " + target.shortString() : "") + extra, Formatting.YELLOW);
		}
		return 1;
	}

	/** What a run does: everything, or just part of it. */
	enum Mode { ALL, TIMER, FILL, CLOCK, STICK, COLLECT, DEPOSIT }

	static Mode mode = Mode.ALL;

	private static int start(Phase from) {
		return start(from, Mode.ALL);
	}

	private static int start(Phase from, Mode m) {
		stop(null, true); // anything already running
		mode = m;
		MinecraftClient c = MinecraftClient.getInstance();
		if (c.player == null) {
			return 0;
		}
		if (config.cowPresses.isEmpty() && config.sheepPresses.isEmpty() || config.cellar.isEmpty()
				|| (config.cowChests.isEmpty() && config.sheepChests.isEmpty())) {
			scan(false);
		}
		if (config.cowPresses.isEmpty() && config.sheepPresses.isEmpty() && from != Phase.DEPOSIT) {
			say("No presses found. Stand in the press room and /cheese scan, or look at a press and /cheese add cowpress (or sheeppress).", Formatting.RED);
			return 0;
		}
		if (from == Phase.FILL && config.cowChests.isEmpty() && config.sheepChests.isEmpty()) {
			say("No curd chests added (/cheese add cowchest / sheepchest), so skipping straight to the clock round.", Formatting.YELLOW);
			from = Phase.CLOCK;
		}
		if (config.cellar.isEmpty()) {
			say("No cheese cellar chests added yet (/cheese add cellar); it'll stop after picking up the cheese.", Formatting.YELLOW);
		}
		fullPresses.clear();
		putTries.clear();
		currentPress = null;
		emptyChests.clear();
		fullCellar.clear();
		skipped.clear();
		ignoreItems.clear();
		itemTries.clear();
		firstClickAt = from == Phase.STICK ? 1 : 0; // starting at the stick round: no waiting
		stickStage = 0;
		collectAfterDeposit = false;
		sheepTurn = false;
		route = new ArrayList<>();
		if (from == Phase.COLLECT || from == Phase.DEPOSIT) {
			stickStage = 2;
		}
		enter(from == Phase.STICK ? Phase.WAIT : from);
		say("Started (" + from.name().toLowerCase(Locale.ROOT) + "). /cheese stop to stop.", Formatting.GREEN);
		return 1;
	}

	static void stop(String why, boolean closeScreen) {
		MinecraftClient c = MinecraftClient.getInstance();
		boolean was = phase != Phase.IDLE;
		phase = Phase.IDLE;
		step = Step.PLAN;
		target = null;
		targetItem = null;
		path.clear();
		if (c.options != null) {
			keys(c, false, false);
		}
		if (closeScreen && was && c.player != null && containerOpen(c)) {
			c.player.closeHandledScreen();
		}
		if (why != null && was) {
			say(why, Formatting.YELLOW);
		}
	}

	static void enter(Phase p) {
		if (mode != Mode.ALL && phase != Phase.IDLE) {
			boolean sticks = mode == Mode.TIMER || mode == Mode.STICK;
			if (sticks && p == Phase.COLLECT) {
				p = Phase.WAIT; // just the timer: no picking up between the stick rounds
			}
			boolean allowed = switch (mode) {
				case TIMER -> p == Phase.CLOCK || p == Phase.WAIT || p == Phase.STICK;
				case STICK -> p == Phase.WAIT || p == Phase.STICK;
				case FILL -> p == Phase.FILL;
				case CLOCK -> p == Phase.CLOCK;
				case COLLECT -> p == Phase.COLLECT;
				case DEPOSIT -> p == Phase.DEPOSIT;
				default -> true;
			};
			if (!allowed || (sticks && p == Phase.WAIT && stickStage >= 2)) {
				String done = switch (mode) {
					case FILL -> "Presses filled.";
					case CLOCK -> "Clock round done. Cow presses are ready " + fmt(config.cowWaitSeconds) + " s and sheep presses "
							+ fmt(config.sheepWaitSeconds) + " s after the first click (/cheese only stick).";
					case TIMER, STICK -> "Stick rounds done.";
					case COLLECT -> "Cheese picked up.";
					default -> "Cheese stored.";
				};
				stop("Done: " + done, true);
				return;
			}
		}
		phase = p;
		step = Step.PLAN;
		target = null;
		targetItem = null;
		phaseTicks = 0;
		noItemTicks = 0;
		path.clear();
		if (p == Phase.CLOCK) {
			route = orderRoute(config.cowPresses, config.sheepPresses);
			routeIndex = 0;
		}
		if (p == Phase.STICK) {
			route = orderRoute(stickStage == 0 ? config.cowPresses : config.sheepPresses, List.of());
			routeIndex = 0;
		}
		if (p == Phase.WAIT && firstClickAt == 0) {
			firstClickAt = System.currentTimeMillis();
		}
	}

	/** All presses (cow then sheep), each side visited nearest-first. */
	static List<Spot> orderRoute(List<Spot> first, List<Spot> second) {
		MinecraftClient c = MinecraftClient.getInstance();
		Vec3d from = new Vec3d(c.player.getX(), c.player.getY(), c.player.getZ());
		List<Spot> out = new ArrayList<>();
		for (List<Spot> side : List.of(first, second)) {
			List<Spot> left = new ArrayList<>();
			for (Spot s : side) {
				if (!skipped.contains(s)) {
					left.add(s); // leaves out things that turned out not to be presses
				}
			}
			while (!left.isEmpty()) {
				Spot best = null;
				double bd = Double.MAX_VALUE;
				for (Spot s : left) {
					double d = s.aim().squaredDistanceTo(from);
					if (d < bd) {
						bd = d;
						best = s;
					}
				}
				left.remove(best);
				out.add(best);
				from = best.aim();
			}
		}
		return out;
	}

	// ------------------------------------------------------------------ items

	static String name(ItemStack s) {
		return s.getName().getString().toLowerCase(Locale.ROOT);
	}

	static Predicate<ItemStack> curds(boolean sheep) {
		String animal = sheep ? config.sheepWord : config.cowWord;
		return s -> !s.isEmpty() && name(s).contains(config.curdWord) && name(s).contains(animal);
	}

	static Predicate<ItemStack> cheese() {
		return s -> !s.isEmpty() && name(s).contains(config.cheeseWord) && !name(s).contains(config.curdWord);
	}

	static int count(PlayerInventory inv, Predicate<ItemStack> m) {
		int n = 0;
		for (int i = 0; i < 36; i++) {
			if (m.test(inv.getStack(i))) {
				n += inv.getStack(i).getCount();
			}
		}
		return n;
	}

	static boolean hasRoom(PlayerInventory inv, Predicate<ItemStack> m) {
		for (int i = 0; i < 36; i++) {
			ItemStack s = inv.getStack(i);
			if (s.isEmpty() || (m.test(s) && s.getCount() < s.getMaxCount())) {
				return true;
			}
		}
		return false;
	}

	/** Holds a hotbar slot that won't start the press by accident (not a clock or a stick). */
	static void selectPlainSlot(ClientPlayerEntity p) {
		PlayerInventory inv = p.getInventory();
		int pick = -1;
		for (int h = 0; h < 9 && pick < 0; h++) {
			if (inv.getStack(h).isEmpty()) {
				pick = h;
			}
		}
		for (int h = 0; h < 9 && pick < 0; h++) {
			ItemStack s = inv.getStack(h);
			if (!s.isOf(Items.CLOCK) && !s.isOf(Items.STICK) && !s.contains(net.minecraft.component.DataComponentTypes.FOOD)) {
				pick = h;
			}
		}
		if (pick >= 0 && inv.getSelectedSlot() != pick) {
			inv.setSelectedSlot(pick);
		}
	}

	/** Puts the tool (clock / stick) in your hand. False if you don't have one. */
	static boolean holdTool(MinecraftClient c, net.minecraft.item.Item tool) {
		ClientPlayerEntity p = c.player;
		PlayerInventory inv = p.getInventory();
		if (inv.getStack(inv.getSelectedSlot()).isOf(tool)) {
			return true;
		}
		for (int h = 0; h < 9; h++) {
			if (inv.getStack(h).isOf(tool)) {
				inv.setSelectedSlot(h);
				return true;
			}
		}
		for (int i = 9; i < 36; i++) {
			if (inv.getStack(i).isOf(tool)) {
				int h = inv.getSelectedSlot();
				// swap it into the slot you're holding (screen slot i = inventory slot i for 9-35)
				c.interactionManager.clickSlot(p.playerScreenHandler.syncId, i, h, SlotActionType.SWAP, p);
				return true;
			}
		}
		return false;
	}

	static boolean containerOpen(MinecraftClient c) {
		return c.currentScreen instanceof HandledScreen<?> && !(c.currentScreen instanceof InventoryScreen);
	}

	static BlockPos otherHalf(BlockState st, BlockPos p) {
		if (!(st.getBlock() instanceof ChestBlock)) {
			return null;
		}
		ChestType t = st.get(ChestBlock.CHEST_TYPE);
		if (t == ChestType.SINGLE) {
			return null;
		}
		Direction f = st.get(ChestBlock.FACING);
		return p.offset(t == ChestType.LEFT ? f.rotateYClockwise() : f.rotateYCounterclockwise());
	}

	// ------------------------------------------------------------------ input

	static void keys(MinecraftClient c, boolean forward, boolean jump) {
		c.options.forwardKey.setPressed(forward);
		c.options.backKey.setPressed(false);
		c.options.leftKey.setPressed(false);
		c.options.rightKey.setPressed(false);
		c.options.jumpKey.setPressed(jump);
		c.options.sprintKey.setPressed(false);
	}

	static void rightClick(MinecraftClient c) {
		KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(c.options.useKey.getBoundKeyTranslationKey()));
	}

	static void lookAt(ClientPlayerEntity p, Vec3d t) {
		Vec3d eye = p.getEyePos();
		double dx = t.x - eye.x, dy = t.y - eye.y, dz = t.z - eye.z;
		float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
		float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
		p.setYaw(yaw);
		p.setHeadYaw(yaw);
		p.setPitch(Math.max(-90f, Math.min(90f, pitch)));
	}

	// ------------------------------------------------------------------ tick

	private static void tick(MinecraftClient c) {
		if (phase == Phase.IDLE) {
			return;
		}
		if (c.player == null || c.world == null) {
			stop(null, false);
			return;
		}
		if (!c.player.isAlive()) {
			stop("Stopped: you died.", false);
			return;
		}
		phaseTicks++;
		switch (phase) {
			case FILL -> tickFill(c);
			case CLOCK, STICK -> tickPressRound(c);
			case WAIT -> tickWait(c);
			case COLLECT -> tickCollect(c);
			case DEPOSIT -> tickDeposit(c);
			default -> {
			}
		}
	}

	// ---- scan: find the presses and chests from the known layout

	/** Finds the presses, curd chests and cellar chests and replaces the lists with them. */
	static void scan(boolean loud) {
		MinecraftClient c = MinecraftClient.getInstance();
		if (c.player == null || c.world == null) {
			return;
		}
		Map<String, Integer> names = new HashMap<>();
		List<Spot> cowP = scanPresses(c, config.cowAisleX1, config.cowAisleX2, names);
		List<Spot> sheepP = scanPresses(c, config.sheepAisleX1, config.sheepAisleX2, names);
		List<Spot> cowC = scanChests(c, config.cowChestBox);
		List<Spot> sheepC = scanChests(c, config.sheepChestBox);
		List<Spot> cel = scanCellar(c);
		if (cowP.isEmpty() && sheepP.isEmpty() && cowC.isEmpty() && sheepC.isEmpty() && cel.isEmpty()) {
			say("Found nothing: go to the cheese press room (near " + (int) config.cowAisleX1 + " " + (int) config.aisleY + " "
					+ (int) config.aisleZ[0] + ") and try again.", Formatting.RED);
			return;
		}
		// keep anything you added by hand
		config.cowPresses.removeIf(x -> x.auto);
		config.sheepPresses.removeIf(x -> x.auto);
		config.cowChests.removeIf(x -> x.auto);
		config.sheepChests.removeIf(x -> x.auto);
		config.cellar.removeIf(x -> x.auto);
		config.cowPresses.addAll(cowP);
		config.sheepPresses.addAll(sheepP);
		config.cowChests.addAll(cowC);
		config.sheepChests.addAll(sheepC);
		config.cellar.addAll(cel);
		save();
		say("Found " + cowP.size() + " cow presses, " + sheepP.size() + " sheep presses, " + cowC.size() + " cow curd chests, "
				+ sheepC.size() + " sheep curd chests, " + cel.size() + " cheese cellar chests.", Formatting.GREEN);
		if (loud && !names.isEmpty()) {
			StringBuilder sb = new StringBuilder("Press parts hit: ");
			names.forEach((k, v) -> sb.append(k).append(" x").append(v).append("  "));
			say(sb.toString(), Formatting.GRAY);
		}
	}

	static boolean terrain(BlockState st) {
		Block b = st.getBlock();
		return b == Blocks.STONE || b == Blocks.COBBLESTONE || b == Blocks.GRAVEL || b == Blocks.DIRT || b == Blocks.ANDESITE
				|| b == Blocks.DIORITE || b == Blocks.GRANITE || b == Blocks.STONE_BRICKS || b == Blocks.TORCH || b == Blocks.WALL_TORCH
				|| b == Blocks.TUFF || b == Blocks.DEEPSLATE || b == Blocks.COARSE_DIRT || b instanceof ChestBlock
				|| b instanceof net.minecraft.block.AbstractSignBlock;
	}

	/**
	 * Walks a virtual eye along each aisle, looking south and a little down like you do with the
	 * autoclicker, and notes what it hits right in front: every thing hit a few times is a press.
	 */
	static List<Spot> scanPresses(MinecraftClient c, double x1, double x2, Map<String, Integer> names) {
		ClientWorld w = c.world;
		double pitch = Math.toRadians(config.pressPitch);
		Vec3d dir = new Vec3d(0, -Math.sin(pitch), Math.cos(pitch));
		double eyeH = c.player.getEyeY() - c.player.getY();
		List<Spot> out = new ArrayList<>();
		for (double az : config.aisleZ) {
			Map<String, double[]> hits = new HashMap<>(); // key -> [n, sum x, sum hx, sum hy, sum hz, bx, by, bz]
			for (double x = Math.min(x1, x2); x <= Math.max(x1, x2) + 1e-6; x += 0.2) {
				Vec3d eye = new Vec3d(x, config.aisleY + eyeH, az);
				Vec3d end = eye.add(dir.multiply(3.0));
				BlockHitResult bh = w.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, c.player));
				Vec3d hit = null;
				String key = null;
				BlockPos pos = null;
				String name = null;
				if (bh.getType() == HitResult.Type.BLOCK) {
					hit = bh.getPos();
					pos = bh.getBlockPos();
					BlockState st = w.getBlockState(pos);
					if (!terrain(st)) {
						key = "b" + pos.asLong();
						name = st.getBlock().getName().getString();
					} else {
						hit = null;
					}
				}
				double far = hit == null ? 3.0 : hit.distanceTo(eye);
				for (net.minecraft.entity.Entity e : w.getOtherEntities(c.player, new Box(eye, end).expand(1.0))) {
					if (e instanceof net.minecraft.entity.player.PlayerEntity || e instanceof ItemEntity) {
						continue;
					}
					java.util.Optional<Vec3d> eh = e.getBoundingBox().raycast(eye, end);
					if (eh.isPresent() && eh.get().distanceTo(eye) < far) {
						far = eh.get().distanceTo(eye);
						hit = eh.get();
						key = "e" + e.getId();
						pos = BlockPos.ofFloored(e.getX(), e.getY(), e.getZ());
						name = e.getType().getName().getString();
					}
				}
				if (key == null || hit == null || Math.abs(hit.z - az) > 2.6) {
					continue;
				}
				double[] h = hits.computeIfAbsent(key, k -> new double[8]);
				h[0]++;
				h[1] += x;
				h[2] += hit.x;
				h[3] += hit.y;
				h[4] += hit.z;
				h[5] = pos.getX();
				h[6] = pos.getY();
				h[7] = pos.getZ();
				names.merge(name, 1, Integer::sum);
			}
			List<double[]> found = new ArrayList<>(hits.values());
			found.sort((a, b) -> Double.compare(a[1] / a[0], b[1] / b[0]));
			for (double[] h : found) {
				if (h[0] < 2) {
					continue; // a thin post or a stray hit, not the press
				}
				Vec3d aim = new Vec3d(h[2] / h[0], h[3] / h[0], h[4] / h[0]).add(dir.multiply(0.05));
				Spot s = new Spot(new BlockPos((int) h[5], (int) h[6], (int) h[7]), aim);
				s.auto = true;
				s.hasStand = true;
				s.sx = h[1] / h[0];
				s.sy = config.aisleY;
				s.sz = az;
				out.add(s);
			}
		}
		return out;
	}

	/** Chests in the box whose front is open (so they can be clicked), one per double chest. */
	static List<Spot> scanChests(MinecraftClient c, int[] box) {
		ClientWorld w = c.world;
		List<Spot> out = new ArrayList<>();
		if (box == null || box.length < 6) {
			return out;
		}
		Set<BlockPos> have = new HashSet<>();
		for (BlockPos p : BlockPos.iterate(new BlockPos(box[0], box[1], box[2]), new BlockPos(box[3], box[4], box[5]))) {
			BlockState st = w.getBlockState(p);
			if (!(st.getBlock() instanceof ChestBlock) || have.contains(p)) {
				continue;
			}
			Direction f = st.get(ChestBlock.FACING);
			// any way round (the curd chests are sideways): it just needs a side you can click
			Direction open = null;
			for (Direction d : new Direction[] {Direction.NORTH, f, Direction.EAST, Direction.WEST, Direction.SOUTH, Direction.UP}) {
				BlockPos n = p.offset(d);
				if (w.getBlockState(n).getCollisionShape(w, n).isEmpty()) {
					open = d;
					break;
				}
			}
			if (open == null) {
				continue; // buried behind other blocks
			}
			if (reservedSign(w, p.toImmutable()) || (otherHalf(st, p) != null && reservedSign(w, otherHalf(st, p.toImmutable())))) {
				continue; // "reserved / for trade, don't take"
			}
			BlockPos ip = p.toImmutable();
			have.add(ip);
			BlockPos other = otherHalf(st, ip);
			if (other != null) {
				have.add(other);
			}
			Vec3d aim = open == Direction.UP ? Vec3d.ofCenter(ip).add(0, 0.38, 0)
					: Vec3d.ofCenter(ip).add(open.getOffsetX() * 0.46, -0.06, open.getOffsetZ() * 0.46);
			Spot s = new Spot(ip, aim);
			s.auto = true;
			out.add(s);
		}
		return out;
	}

	/** A sign on this chest saying it's reserved / for a trade / not to take from it. */
	static boolean reservedSign(ClientWorld w, BlockPos chest) {
		for (Direction d : Direction.values()) {
			if (w.getBlockEntity(chest.offset(d)) instanceof net.minecraft.block.entity.SignBlockEntity sign) {
				StringBuilder text = new StringBuilder();
				for (Text t : sign.getFrontText().getMessages(false)) {
					text.append(t.getString()).append(' ');
				}
				String l = text.toString().toLowerCase(Locale.ROOT);
				if (l.contains("reserved") || l.contains("trad") || l.contains("dont take") || l.contains("don't take")) {
					return true;
				}
			}
		}
		return false;
	}

	/** Chests with a "cheese cellar" sign on them near the cellar, left (north) ones first, low ones first. */
	static List<Spot> scanCellar(MinecraftClient c) {
		ClientWorld w = c.world;
		List<Spot> out = new ArrayList<>();
		int[] cc = config.cellarCenter;
		int r = config.cellarRadius;
		Set<BlockPos> have = new HashSet<>();
		for (BlockPos p : BlockPos.iterate(new BlockPos(cc[0] - r, cc[1] - 4, cc[2] - r), new BlockPos(cc[0] + r, cc[1] + 6, cc[2] + r))) {
			if (!(w.getBlockEntity(p) instanceof net.minecraft.block.entity.SignBlockEntity sign)) {
				continue;
			}
			StringBuilder text = new StringBuilder();
			for (Text t : sign.getFrontText().getMessages(false)) {
				text.append(t.getString()).append(' ');
			}
			for (Text t : sign.getBackText().getMessages(false)) {
				text.append(t.getString()).append(' ');
			}
			if (!text.toString().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").contains(config.cellarSign)) {
				continue;
			}
			BlockState st = w.getBlockState(p);
			if (!(st.getBlock() instanceof net.minecraft.block.WallSignBlock)) {
				continue;
			}
			Direction f = st.get(net.minecraft.block.WallSignBlock.FACING);
			BlockPos chest = p.offset(f.getOpposite()).toImmutable();
			BlockState cs = w.getBlockState(chest);
			if (!(cs.getBlock() instanceof ChestBlock) || have.contains(chest)) {
				continue;
			}
			have.add(chest);
			BlockPos other = otherHalf(cs, chest);
			if (other != null) {
				have.add(other);
			}
			// aim at the strip of the chest's front below the sign
			Vec3d aim = new Vec3d(chest.getX() + 0.5 + f.getOffsetX() * 0.46, chest.getY() + 0.14, chest.getZ() + 0.5 + f.getOffsetZ() * 0.46);
			Spot s = new Spot(chest, aim);
			s.auto = true;
			out.add(s);
		}
		out.sort((a, b) -> a.z != b.z ? Integer.compare(a.z, b.z) : a.y != b.y ? Integer.compare(a.y, b.y) : Integer.compare(a.x, b.x));
		return out;
	}

	// ---- fill

	private static void tickFill(MinecraftClient c) {
		if (step == Step.PLAN) {
			PlayerInventory inv = c.player.getInventory();
			List<Spot> presses = sheepTurn ? config.sheepPresses : config.cowPresses;
			List<Spot> chests = sheepTurn ? config.sheepChests : config.cowChests;
			Predicate<ItemStack> m = curds(sheepTurn);
			List<Spot> openPresses = new ArrayList<>();
			for (Spot s : presses) {
				if (!fullPresses.contains(s) && !skipped.contains(s)) {
					openPresses.add(s);
				}
			}
			String side = sheepTurn ? "sheep" : "cow";
			if (openPresses.isEmpty() || (count(inv, m) == 0 && chests.stream().allMatch(s -> emptyChests.contains(s) || skipped.contains(s)))) {
				if (!openPresses.isEmpty() && !presses.isEmpty()) {
					say("Out of " + side + " curds (" + (presses.size() - openPresses.size()) + "/" + presses.size() + " " + side + " presses full).", Formatting.YELLOW);
				}
				if (!sheepTurn) {
					sheepTurn = true;
					currentPress = null;
					return;
				}
				say("Presses filled. Starting the clock round.", Formatting.GREEN);
				enter(Phase.CLOCK);
				return;
			}
			if (count(inv, m) > 0) {
				// keep filling the same press until it's full, then the next nearest
				Spot p = currentPress != null && openPresses.contains(currentPress) ? currentPress : nearest(c, openPresses);
				currentPress = p;
				go(c, p, Act.PUT);
			} else {
				List<Spot> left = new ArrayList<>();
				for (Spot s : chests) {
					if (!emptyChests.contains(s) && !skipped.contains(s)) {
						left.add(s);
					}
				}
				go(c, nearest(c, left), Act.TAKE);
			}
			return;
		}
		visit(c);
		if (step == Step.DONE) {
			step = Step.PLAN;
		}
	}

	static Spot nearest(MinecraftClient c, List<Spot> l) {
		Vec3d at = new Vec3d(c.player.getX(), c.player.getY(), c.player.getZ());
		Spot best = null;
		double bd = Double.MAX_VALUE;
		for (Spot s : l) {
			double d = s.aim().squaredDistanceTo(at);
			if (d < bd) {
				bd = d;
				best = s;
			}
		}
		return best;
	}

	/** Starts going to a spot to do something there. */
	static void go(MinecraftClient c, Spot s, Act a) {
		target = s;
		targetItem = null;
		act = a;
		replans = 0;
		Arrays.fill(work, 0);
		if (a != Act.PICKUP && clickableFromHere(c)) {
			// already in reach (the next chest in the same wall): no walking
			path.clear();
			keys(c, false, false);
			step = Step.AIM;
			ticks = 0;
			return;
		}
		planTo(c);
	}

	/** Can you click the target from where you're standing right now? */
	static boolean clickableFromHere(MinecraftClient c) {
		if (target == null || !c.player.isOnGround()) {
			return false;
		}
		Vec3d eye = c.player.getEyePos();
		double reach = Math.min(config.reach, c.player.getBlockInteractionRange() - 0.2);
		return eye.distanceTo(target.aim()) <= reach && visible(c, eye, target.aim(), target.pos());
	}

	/** Plans a path to somewhere {@link #target} can be clicked from. */
	static void planTo(MinecraftClient c) {
		Vec3d aim = target.aim();
		Grid g = Grid.around(c, aim);
		Vec3d eyeOff = new Vec3d(0, c.player.getEyeY() - c.player.getY(), 0);
		double reach = Math.min(config.reach, c.player.getBlockInteractionRange() - 0.2);
		int best = g.bestCell((x, y, z) -> {
			Vec3d eye = new Vec3d(x + 0.5, y, z + 0.5).add(eyeOff);
			return eye.distanceTo(aim) <= reach && visible(c, eye, aim, target.pos());
		}, (x, y, z) -> target.hasStand ? Math.hypot(x + 0.5 - target.sx, z + 0.5 - target.sz) * 1.5 + Math.abs(y - target.sy) * 3
				: new Vec3d(x + 0.5, y + 1.6, z + 0.5).distanceTo(aim) * 0.2);
		startPath(c, g, best);
	}

	static void startPath(MinecraftClient c, Grid g, int cell) {
		path.clear();
		pathIndex = 0;
		bestDist = Double.MAX_VALUE;
		bestTick = 0;
		walkTicks = 0;
		strafeTicks = 0;
		if (cell < 0) {
			failTarget(c, "can't find a spot to reach it from");
			return;
		}
		path.addAll(g.pathTo(cell));
		step = Step.WALK;
	}

	static void failTarget(MinecraftClient c, String why) {
		keys(c, false, false);
		if (target != null) {
			if (!target.auto) {
				say("Skipped " + target.shortString() + ": " + why + ".", Formatting.RED);
			}
			skipped.add(target);
		} else if (targetItem != null) {
			ignoreItems.add(targetItem.getId());
		}
		target = null;
		targetItem = null;
		step = Step.DONE;
	}

	/** Can you see (and click) {@code aim} from {@code eye}? */
	static boolean visible(MinecraftClient c, Vec3d eye, Vec3d aim, BlockPos pos) {
		Vec3d end = eye.add(aim.subtract(eye).multiply(1.02));
		BlockHitResult hit = c.world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, c.player));
		if (hit.getType() == HitResult.Type.MISS) {
			return true;
		}
		if (hit.getBlockPos().equals(pos)) {
			return true;
		}
		BlockPos other = otherHalf(c.world.getBlockState(pos), pos);
		if (other != null && hit.getBlockPos().equals(other)) {
			return true;
		}
		return hit.getPos().distanceTo(eye) >= eye.distanceTo(aim) - 0.25; // hit right at the point
	}

	/** Walks, aims and does {@link #act} at {@link #target}. Sets step DONE when finished. */
	static void visit(MinecraftClient c) {
		ClientPlayerEntity p = c.player;
		switch (step) {
			case WALK -> {
				if (containerOpen(c)) {
					p.closeHandledScreen();
				}
				int r = walk(c);
				if (r == 1 && target != null && walkTicks % 2 == 0 && clickableFromHere(c)) {
					r = 0; // close enough to click it already: stop here
				}
				if (r == 0) {
					keys(c, false, false);
					step = Step.AIM;
					ticks = 0;
					tries = 0;
				} else if (r < 0) {
					keys(c, false, false);
					if (++replans > 3) {
						failTarget(c, "got stuck walking there");
					} else if (targetItem != null) {
						planToItem(c);
					} else {
						planTo(c);
					}
				}
			}
			case AIM -> {
				Vec3d v = p.getVelocity();
				if (targetItem != null) {
					step = Step.ACT;
					ticks = 0;
					return;
				}
				if (ticks == 0) {
					aimPoint = target.aim();
					aimTries = 0;
				}
				lookAt(p, aimPoint);
				if (ticks++ < 1 || (ticks < 8 && v.x * v.x + v.z * v.z > 0.004)) {
					return; // stop moving and settle the aim
				}
				if (!onTarget(c)) {
					// the crosshair is on something else (the next press, a sign...): try other points on it
					List<Vec3d> cands = aimCandidates(c);
					if (aimTries >= cands.size() * 2) {
						if (++replans > 3) {
							failTarget(c, "can't get the crosshair on it");
						} else {
							planTo(c);
						}
						return;
					}
					aimPoint = cands.get(aimTries++ % cands.size());
					return;
				}
				if (act == Act.CLICK) {
					clicksLeft = Math.max(1, (int) Math.round(config.clickSeconds * 20));
				} else {
					selectPlainSlot(p);
				}
				step = Step.ACT;
				ticks = 0;
				Arrays.fill(work, 0);
			}
			case ACT -> {
				switch (act) {
					case CLICK -> actClick(c);
					case TAKE -> actContainer(c, true);
					case PUT, STORE -> actContainer(c, false);
					case PICKUP -> actPickup(c);
				}
			}
			default -> {
			}
		}
	}

	/** Right-clicks the press every tick for a moment (the autoclicker), then moves on. */
	static void actClick(MinecraftClient c) {
		ClientPlayerEntity p = c.player;
		if (containerOpen(c)) {
			p.closeHandledScreen(); // clicked it without the tool: that just opens it
		}
		lookAt(p, aimPoint);
		if (firstClickAt == 0 && phase == Phase.CLOCK) {
			firstClickAt = System.currentTimeMillis();
		}
		if (clicksLeft-- > 0) {
			rightClick(c);
			return;
		}
		step = Step.DONE;
	}

	/**
	 * Opens the chest / press and moves items. work: [0] opened?, [1] open tries, [2] ticks since
	 * the click, [3] settle ticks, [4] next slot, [5] moved, [6] rescans, [7] wait-after ticks.
	 */
	static void actContainer(MinecraftClient c, boolean take) {
		ClientPlayerEntity p = c.player;
		if (!containerOpen(c)) {
			if (work[0] == 1 && work[3] > 0) {
				// it closed on us after it was open: count it as done
				finishContainer(c, take);
				return;
			}
			if (work[2] == 0 || work[2] > 30) {
				if (work[1] >= 3) {
					failTarget(c, "it didn't open after 3 tries");
					return;
				}
				lookAt(p, aimPoint);
				HitResult h = c.crosshairTarget;
				if (h == null || h.getType() == HitResult.Type.MISS) {
					if (++work[6] > 20) {
						failTarget(c, "can't aim at it from here");
					}
					return;
				}
				rightClick(c);
				work[1]++;
				work[2] = 1;
				return;
			}
			work[2]++;
			return;
		}
		work[0] = 1;
		PlayerInventory inv = p.getInventory();
		ScreenHandler handler = p.currentScreenHandler;
		if (work[3]++ < 2) {
			return; // let the contents arrive
		}
		if (take && work[5] == 0 && work[3] < 10) {
			boolean any = false;
			for (Slot sl : handler.slots) {
				if (sl.inventory != inv && sl.hasStack()) {
					any = true;
					break;
				}
			}
			if (!any) {
				return; // nothing shown yet: wait a little longer before calling it empty
			}
		}
		if (work[7] > 0) {
			if (++work[7] > 3) {
				finishContainer(c, take);
			}
			return;
		}
		Predicate<ItemStack> m = matcher();
		while (work[4] < handler.slots.size()) {
			Slot slot = handler.slots.get(work[4]++);
			boolean mine = slot.inventory == inv;
			if (mine == take || !slot.hasStack() || !m.test(slot.getStack())) {
				continue;
			}
			if (take && !hasRoom(inv, m)) {
				break;
			}
			c.interactionManager.clickSlot(handler.syncId, slot.id, 0, SlotActionType.QUICK_MOVE, p);
			work[5]++;
			return;
		}
		work[7] = 1; // done clicking: wait a moment, then check what happened
	}

	static int aimTries;
	static final Map<Spot, Integer> putTries = new HashMap<>();

	/** Is the crosshair on the target (or the other half of its double chest)? */
	static boolean onTarget(MinecraftClient c) {
		HitResult h = c.crosshairTarget;
		if (h instanceof EntityHitResult && h.getType() == HitResult.Type.ENTITY) {
			return true; // a press made of an entity
		}
		if (!(h instanceof BlockHitResult b) || h.getType() != HitResult.Type.BLOCK) {
			return false;
		}
		BlockPos pos = target.pos();
		if (b.getBlockPos().equals(pos)) {
			return true;
		}
		BlockPos other = otherHalf(c.world.getBlockState(pos), pos);
		return other != null && b.getBlockPos().equals(other);
	}

	/** Other points on the target to aim at: its middle, the point nearest you, and spots across its faces. */
	static List<Vec3d> aimCandidates(MinecraftClient c) {
		BlockPos pos = target.pos();
		BlockState st = c.world.getBlockState(pos);
		Box box;
		try {
			box = st.getOutlineShape(c.world, pos).getBoundingBox().offset(pos);
		} catch (Exception e) {
			box = new Box(pos);
		}
		Vec3d eye = c.player.getEyePos();
		Vec3d mid = box.getCenter();
		List<Vec3d> out = new ArrayList<>();
		Vec3d near = new Vec3d(Math.max(box.minX, Math.min(box.maxX, eye.x)), Math.max(box.minY, Math.min(box.maxY, eye.y)), Math.max(box.minZ, Math.min(box.maxZ, eye.z)));
		out.add(near.add(mid.subtract(near).multiply(0.1)));
		out.add(mid);
		for (double fy : new double[] {0.5, 0.2, 0.8}) {
			for (double fh : new double[] {0.5, 0.2, 0.8}) {
				double y = box.minY + (box.maxY - box.minY) * fy;
				double x = box.minX + (box.maxX - box.minX) * fh;
				double z = box.minZ + (box.maxZ - box.minZ) * fh;
				// on the face that points at you
				double fx = eye.x < box.minX ? box.minX + 0.02 : eye.x > box.maxX ? box.maxX - 0.02 : x;
				double fz = eye.z < box.minZ ? box.minZ + 0.02 : eye.z > box.maxZ ? box.maxZ - 0.02 : z;
				out.add(new Vec3d(fx, y, fz));
			}
		}
		return out;
	}

	static Predicate<ItemStack> matcher() {
		return act == Act.STORE ? cheese() : curds(sheepTurn);
	}

	static void finishContainer(MinecraftClient c, boolean take) {
		ClientPlayerEntity p = c.player;
		Predicate<ItemStack> m = matcher();
		PlayerInventory inv = p.getInventory();
		int leftInContainer = 0;
		boolean wasOpen = containerOpen(c);
		boolean room = false; // the press / chest still has space for more
		if (wasOpen) {
			for (Slot s : p.currentScreenHandler.slots) {
				if (s.inventory == inv) {
					continue;
				}
				if (s.hasStack() && m.test(s.getStack())) {
					leftInContainer += s.getStack().getCount();
				}
				ItemStack st = s.getStack();
				if (st.isEmpty() || (m.test(st) && st.getCount() < st.getMaxCount())) {
					room = true;
				}
			}
			p.closeHandledScreen();
		}
		int inInv = count(inv, m);
		switch (act) {
			case TAKE -> {
				if (leftInContainer == 0) {
					emptyChests.add(target);
				}
				if (inInv == 0 && leftInContainer > 0) {
					stop("Stopped: your inventory is full, there's no room for curds.", true);
					return;
				}
			}
			case PUT -> {
				if (!wasOpen) {
					// closed before we could look: try this press again (but not forever)
					if (putTries.merge(target, 1, Integer::sum) >= 4) {
						fullPresses.add(target);
						currentPress = null;
					}
				} else if (!room) {
					fullPresses.add(target); // no space left in it
					currentPress = null;
				} else if (inInv > 0 && work[5] == 0) {
					// it has space but nothing went in: count it, so it doesn't loop on a press that won't take curds
					if (putTries.merge(target, 1, Integer::sum) >= 3) {
						fullPresses.add(target);
						currentPress = null;
					}
				}
				// otherwise it still has space: come back with more curds
			}
			case STORE -> {
				if (inInv > 0) {
					fullCellar.add(target);
				}
			}
			default -> {
			}
		}
		step = Step.DONE;
	}

	// ---- press rounds

	private static void tickPressRound(MinecraftClient c) {
		boolean clock = phase == Phase.CLOCK;
		if (step == Step.PLAN) {
			if (routeIndex >= route.size()) {
				if (clock) {
					enter(Phase.WAIT);
				} else {
					say("Every " + (stickStage == 0 ? "cow" : "sheep") + " press unlocked. Picking up the cheese.", Formatting.GREEN);
					stickStage++;
					enter(Phase.COLLECT);
				}
				return;
			}
			if (!holdTool(c, clock ? Items.CLOCK : Items.STICK)) {
				stop("Stopped: you need a " + (clock ? "clock" : "stick") + " in your inventory.", true);
				return;
			}
			Spot s = route.get(routeIndex);
			go(c, s, Act.CLICK);
			return;
		}
		if (step == Step.AIM) {
			holdTool(c, clock ? Items.CLOCK : Items.STICK);
		}
		visit(c);
		if (step == Step.DONE) {
			routeIndex++;
			step = Step.PLAN;
		}
	}

	private static void tickWait(MinecraftClient c) {
		if (stickStage >= 2) {
			finishRun(c);
			return;
		}
		List<Spot> side = stickStage == 0 ? config.cowPresses : config.sheepPresses;
		if (side.isEmpty()) {
			stickStage++;
			return;
		}
		long left = firstClickAt + (long) (stickWait() * 1000) - System.currentTimeMillis();
		keys(c, false, false);
		String kind = stickStage == 0 ? "cow" : "sheep";
		if (left <= 0) {
			say("Wait over. Starting the stick round for the " + kind + " presses.", Formatting.GREEN);
			enter(Phase.STICK);
			return;
		}
		if (phaseTicks % 10 == 1) {
			bar("pressing, " + kind + " stick round in " + (left / 1000 + 1) + " s");
		}
	}

	static double stickWait() {
		return stickStage == 0 ? config.cowWaitSeconds : config.sheepWaitSeconds;
	}

	// ---- collect

	static Box pressArea() {
		Box b = null;
		for (List<Spot> l : List.of(config.cowPresses, config.sheepPresses)) {
			for (Spot s : l) {
				Box one = new Box(s.pos());
				b = b == null ? one : b.union(one);
			}
		}
		return b == null ? null : b.expand(6, 3, 6);
	}

	private static void tickCollect(MinecraftClient c) {
		if (step == Step.PLAN) {
			if (phaseTicks < 30) {
				keys(c, false, false);
				return; // let the cheese land first
			}
			PlayerInventory inv = c.player.getInventory();
			if (!hasRoom(inv, cheese())) {
				collectAfterDeposit = true;
				say("Inventory full, storing the cheese first.", Formatting.YELLOW);
				enter(Phase.DEPOSIT);
				return;
			}
			Box area = pressArea();
			ItemEntity best = null;
			double bd = Double.MAX_VALUE;
			if (area != null) {
				for (ItemEntity e : c.world.getEntitiesByClass(ItemEntity.class, area, e -> cheese().test(e.getStack()) && !ignoreItems.contains(e.getId()))) {
					double d = e.squaredDistanceTo(c.player);
					if (d < bd) {
						bd = d;
						best = e;
					}
				}
			}
			if (best == null) {
				keys(c, false, false);
				if (++noItemTicks > 40) {
					collectAfterDeposit = false;
					enter(Phase.DEPOSIT);
				}
				return;
			}
			noItemTicks = 0;
			target = null;
			targetItem = best;
			act = Act.PICKUP;
			replans = 0;
			planToItem(c);
			return;
		}
		if (targetItem != null && targetItem.isRemoved()) {
			keys(c, false, false);
			targetItem = null;
			step = Step.PLAN; // picked up (by you or someone else)
			return;
		}
		visit(c);
		if (step == Step.DONE) {
			step = Step.PLAN;
		}
	}

	static void planToItem(MinecraftClient c) {
		Vec3d at = new Vec3d(targetItem.getX(), targetItem.getY(), targetItem.getZ());
		Grid g = Grid.around(c, at);
		int best = g.bestCell((x, y, z) -> Math.hypot(x + 0.5 - at.x, z + 0.5 - at.z) <= 0.9 && Math.abs(y - at.y) <= 1.2,
				(x, y, z) -> Math.hypot(x + 0.5 - at.x, z + 0.5 - at.z));
		if (best < 0) {
			int n = itemTries.merge(targetItem.getId(), 1, Integer::sum);
			ignoreItems.add(targetItem.getId());
			targetItem = null;
			step = Step.DONE;
			return;
		}
		startPath(c, g, best);
	}

	static void actPickup(MinecraftClient c) {
		// standing on it: the pickup happens by itself; give it a moment
		if (ticks++ > 15) {
			int n = itemTries.merge(targetItem.getId(), 1, Integer::sum);
			if (n >= 2) {
				ignoreItems.add(targetItem.getId());
			}
			targetItem = null;
			step = Step.DONE;
		}
	}

	// ---- deposit

	private static void tickDeposit(MinecraftClient c) {
		if (step == Step.PLAN) {
			PlayerInventory inv = c.player.getInventory();
			if (count(inv, cheese()) == 0) {
				if (collectAfterDeposit) {
					collectAfterDeposit = false;
					enter(Phase.COLLECT);
					phaseTicks = 30;
					return;
				}
				if (stickStage < 2) {
					enter(Phase.WAIT); // the sheep presses still need their stick round
					return;
				}
				finishRun(c);
				return;
			}
			List<Spot> left = new ArrayList<>();
			for (Spot s : config.cellar) {
				if (!fullCellar.contains(s) && !skipped.contains(s)) {
					left.add(s);
				}
			}
			if (left.isEmpty() && config.cellar.isEmpty() && stickStage < 2) {
				say("No cheese cellar chests found, keeping the cheese for now.", Formatting.YELLOW);
				enter(Phase.WAIT);
				return;
			}
			if (left.isEmpty()) {
				stop(config.cellar.isEmpty() ? "Done: cheese picked up (no cellar chests added, so it's still in your inventory)."
						: "Stopped: every cheese cellar chest is full.", true);
				return;
			}
			go(c, left.get(0), Act.STORE); // in the order you added them
			return;
		}
		visit(c);
		if (step == Step.DONE) {
			step = Step.PLAN;
		}
	}

	static void finishRun(MinecraftClient c) {
		if (mode != Mode.ALL) {
			stop("Done.", true);
			return;
		}
		if (config.loop) {
			say("Cheese stored. Starting over.", Formatting.GREEN);
			fullPresses.clear();
			putTries.clear();
			currentPress = null;
			emptyChests.clear();
			fullCellar.clear();
			skipped.clear();
			ignoreItems.clear();
			itemTries.clear();
			firstClickAt = 0;
			stickStage = 0;
			sheepTurn = false;
			enter(config.cowChests.isEmpty() && config.sheepChests.isEmpty() ? Phase.CLOCK : Phase.FILL);
		} else {
			stop("Done: cheese stored in the cellar.", true);
		}
	}

	// ------------------------------------------------------------------ walking

	/** Follows {@link #path}. 1 = walking, 0 = there, -1 = stuck. */
	static int walk(MinecraftClient c) {
		ClientPlayerEntity p = c.player;
		walkTicks++;
		if (pathIndex >= path.size()) {
			return 0;
		}
		double[] t = path.get(pathIndex);
		boolean last = pathIndex == path.size() - 1;
		double dx = t[0] - p.getX(), dz = t[2] - p.getZ();
		double dist = Math.hypot(dx, dz);
		Vec3d v = p.getVelocity();
		if (dist < bestDist - 0.05) {
			bestDist = dist;
			bestTick = walkTicks;
		}
		if (!last && dist < 0.45 && Math.abs(p.getY() - t[1]) < 0.6) {
			pathIndex++;
			bestDist = Double.MAX_VALUE;
			bestTick = walkTicks;
			return 1;
		}
		if (last && dist < 0.3 && v.x * v.x + v.z * v.z < 0.002) {
			keys(c, false, false);
			return 0;
		}
		if (walkTicks - bestTick > 100) {
			return -1;
		}
		float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
		p.setYaw(yaw);
		p.setHeadYaw(yaw);
		if (p.getPitch() < -10 || p.getPitch() > 40) {
			p.setPitch(20);
		}
		boolean forward = true;
		if (last) {
			// let go early so the slide stops you on it
			double slide = Math.hypot(v.x, v.z) * (1.0 / (1.0 - 0.546));
			forward = dist > slide + 0.1;
		}
		boolean jump = t[1] > p.getY() + 0.5 && p.isOnGround();
		boolean stuck = walkTicks - bestTick > 30;
		if (stuck && p.isOnGround()) {
			jump = true;
		}
		keys(c, forward, jump);
		if (stuck) {
			// slide sideways a little to get round whatever you're caught on
			boolean flip = (walkTicks / 8) % 2 == 0;
			c.options.leftKey.setPressed(flip);
			c.options.rightKey.setPressed(!flip);
		}
		return 1;
	}

	@FunctionalInterface
	interface CellTest {
		boolean test(int x, int y, int z);
	}

	@FunctionalInterface
	interface CellCost {
		double cost(int x, int y, int z);
	}

	/** Walking distances over standable blocks around the player and the goal (steps up/down of 1 block). */
	static final class Grid {
		final int x0, y0, z0, sx, sy, sz;
		final boolean[] ok;
		final double[] dist;
		final int[] prev;

		private Grid(int x0, int y0, int z0, int sx, int sy, int sz) {
			this.x0 = x0;
			this.y0 = y0;
			this.z0 = z0;
			this.sx = sx;
			this.sy = sy;
			this.sz = sz;
			ok = new boolean[sx * sy * sz];
			dist = new double[sx * sy * sz];
			prev = new int[sx * sy * sz];
		}

		int idx(int x, int y, int z) {
			return ((x - x0) * sy + (y - y0)) * sz + (z - z0);
		}

		boolean in(int x, int y, int z) {
			return x >= x0 && y >= y0 && z >= z0 && x < x0 + sx && y < y0 + sy && z < z0 + sz;
		}

		boolean okAt(int x, int y, int z) {
			return in(x, y, z) && ok[idx(x, y, z)];
		}

		static boolean empty(ClientWorld w, BlockPos p) {
			BlockState st = w.getBlockState(p);
			return st.getCollisionShape(w, p).isEmpty() && w.getFluidState(p).isEmpty()
					&& !(st.getBlock() instanceof net.minecraft.block.AbstractFireBlock);
		}

		static boolean standable(ClientWorld w, int x, int y, int z) {
			BlockPos feet = new BlockPos(x, y, z);
			BlockPos below = feet.down();
			if (!empty(w, feet) || !empty(w, feet.up())) {
				return false;
			}
			BlockState b = w.getBlockState(below);
			return !b.getCollisionShape(w, below).isEmpty() && b.getCollisionShape(w, below).getMax(Direction.Axis.Y) <= 1.0;
		}

		static Grid around(MinecraftClient c, Vec3d goal) {
			ClientPlayerEntity p = c.player;
			int px = p.getBlockX(), py = (int) Math.floor(p.getY() + 0.01), pz = p.getBlockZ();
			int gx = (int) Math.floor(goal.x), gy = (int) Math.floor(goal.y), gz = (int) Math.floor(goal.z);
			int minX = Math.min(px, gx) - 10, maxX = Math.max(px, gx) + 10;
			int minZ = Math.min(pz, gz) - 10, maxZ = Math.max(pz, gz) + 10;
			int minY = Math.min(py, gy) - 4, maxY = Math.max(py, gy) + 3;
			// keep it a sensible size
			if (maxX - minX > 160) {
				minX = Math.max(minX, Math.min(px, gx) - 10);
				maxX = Math.min(maxX, minX + 160);
			}
			if (maxZ - minZ > 160) {
				maxZ = Math.min(maxZ, minZ + 160);
			}
			Grid g = new Grid(minX, minY, minZ, maxX - minX + 1, maxY - minY + 1, maxZ - minZ + 1);
			ClientWorld w = c.world;
			for (int x = minX; x <= maxX; x++) {
				for (int y = minY; y <= maxY; y++) {
					for (int z = minZ; z <= maxZ; z++) {
						g.ok[g.idx(x, y, z)] = standable(w, x, y, z);
					}
				}
			}
			g.search(px, py, pz);
			return g;
		}

		void search(int px, int py, int pz) {
			Arrays.fill(dist, Double.MAX_VALUE);
			Arrays.fill(prev, -1);
			if (!in(px, py, pz)) {
				return;
			}
			int start = idx(px, py, pz);
			ok[start] = true;
			dist[start] = 0;
			PriorityQueue<double[]> q = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
			q.add(new double[] {0, start});
			int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
			while (!q.isEmpty()) {
				double[] cur = q.poll();
				int ci = (int) cur[1];
				if (cur[0] > dist[ci]) {
					continue;
				}
				int cz = ci % sz + z0, cy = (ci / sz) % sy + y0, cx = ci / (sz * sy) + x0;
				for (int[] d : dirs) {
					boolean diag = d[0] != 0 && d[1] != 0;
					for (int dy = -1; dy <= 1; dy++) {
						if (diag && dy != 0) {
							continue;
						}
						int nx = cx + d[0], ny = cy + dy, nz = cz + d[1];
						if (!okAt(nx, ny, nz)) {
							continue;
						}
						if (diag && (!okAt(cx + d[0], cy, cz) || !okAt(cx, cy, cz + d[1]))) {
							continue; // don't cut corners
						}
						if (dy == 1 && !clearAbove(cx, cy + 2, cz)) {
							continue; // no room to jump
						}
						if (dy == -1 && !clearAbove(nx, cy + 1, nz)) {
							continue; // something in the way stepping down
						}
						double nd = dist[ci] + (diag ? 1.4142 : 1.0) + (dy != 0 ? 0.6 : 0);
						int ni = idx(nx, ny, nz);
						if (nd < dist[ni] - 1e-9) {
							dist[ni] = nd;
							prev[ni] = ci;
							q.add(new double[] {nd, ni});
						}
					}
				}
			}
		}

		boolean clearAbove(int x, int y, int z) {
			MinecraftClient c = MinecraftClient.getInstance();
			return empty(c.world, new BlockPos(x, y, z));
		}

		/** The reachable cell passing the test with the lowest walk + extra cost, or -1. */
		int bestCell(CellTest test, CellCost extra) {
			List<double[]> cands = new ArrayList<>();
			for (int i = 0; i < dist.length; i++) {
				if (dist[i] == Double.MAX_VALUE) {
					continue;
				}
				int z = i % sz + z0, y = (i / sz) % sy + y0, x = i / (sz * sy) + x0;
				cands.add(new double[] {dist[i] + extra.cost(x, y, z), i});
			}
			cands.sort((a, b) -> Double.compare(a[0], b[0]));
			int tests = 0;
			for (double[] cd : cands) {
				int i = (int) cd[1];
				int z = i % sz + z0, y = (i / sz) % sy + y0, x = i / (sz * sy) + x0;
				if (test.test(x, y, z)) {
					return i;
				}
				if (++tests > 6000) {
					break;
				}
			}
			return -1;
		}

		List<double[]> pathTo(int cell) {
			ArrayDeque<double[]> rev = new ArrayDeque<>();
			for (int i = cell; i >= 0; i = prev[i]) {
				int z = i % sz + z0, y = (i / sz) % sy + y0, x = i / (sz * sy) + x0;
				rev.addFirst(new double[] {x + 0.5, y, z + 0.5});
			}
			List<double[]> out = new ArrayList<>(rev);
			if (out.size() > 1) {
				out.remove(0); // the block you're standing in
			}
			return out;
		}
	}
}
