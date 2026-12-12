package dev.blacksmith;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.AbstractCauldronBlock;
import net.minecraft.block.BarrelBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.s2c.play.ParticleS2CPacket;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * Anvil bot: forges hot metal from your tongs into items (armor plates by default).
 *
 * <ol>
 * <li>Right-clicks the anvil holding tongs with metal ("Tongs (Cast Iron x64)", any metal).</li>
 * <li>In the anvil menu clicks the tab ("Armor"), then the item ("Armor Plate"), then the hammer
 * choice in the Item Hopper screen ("Master").</li>
 * <li>Left-clicks the top of the anvil with the hammer, then hits each white bullseye that pops up.</li>
 * <li>Right-clicks the anvil with empty tongs, then the cauldron (quench).</li>
 * <li>Puts the finished items in the chest.</li>
 * </ol>
 */
public final class Anvil {
	static final class Config {
		int[] anvil;
		double[] anvilAim;
		int[] cauldron;
		double[] cauldronAim;
		int[] chest;
		/** Where you stand to use the anvil: right up against it, looking down on it. */
		double[] stand;
		String tab = "armor";
		String item = "armor plate";
		String hopper = "master";
		/** Metal used per item (Armor Plate: "Requires 4x Hot Cast Iron Ingots"). */
		int metalPer = 4;
		/** Put the finished items in the chest once you have this many. */
		int storeEvery = 1;
		/** Stop after this many hits (0 = keep hitting until no more bullseyes show up). */
		int maxHits = 0;
		/** Ticks to wait before each click in a menu (20 = 1 second), so a laggy server keeps up. */
		int clickDelay = 20;
		/** What the bullseye is ("p:minecraft:end_rod", "e:minecraft:text_display"...), learned with /anvil learn. */
		String bullseye;
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	static Config config = new Config();
	private static Path file;

	enum St { IDLE, OPEN, MENU_TAB, MENU_ITEM, HOPPER, START_HIT, GAME, PICKUP, QUENCH, STORE_WALK, STORE_FWD, STORE_OPEN, STORE_MOVE, STORE_RETURN }

	static St st = St.IDLE;
	static boolean learning;
	static int ticks, tick, tries, hits, made, walkTicks;
	/** When the last menu click happened (ticks in this state), -1 for none. */
	static int clickedAt = -1;
	static long lastSeenBullseye;
	static Vec3d lastHitAt;
	/** Bullseye entities hit this round and where they were when hit. The server may move the same entity to the
	 * next spot, so it only counts as already hit while it's still where it was hit. */
	static final java.util.Map<Integer, Vec3d> hitIds = new java.util.HashMap<>();
	static int pendingId = -1;

	/** The spot just hit stays off limits until the bullseye there has gone; after that a new one there can be hit. */
	static Vec3d blockedSpot;
	static int goneTicks;

	static boolean debug;
	static final java.util.Set<Integer> seenIds = new java.util.HashSet<>();

	static boolean wasHit(Seen s) {
		return blockedSpot != null && s.pos().distanceTo(blockedSpot) < 0.2;
	}

	static void dbg(String m) {
		if (debug) {
			say("[dbg " + ticks + "] " + m, Formatting.GRAY);
		}
	}

	static String xyz(Vec3d v) {
		return String.format(Locale.ROOT, "%.2f %.2f %.2f", v.x, v.y, v.z);
	}
	static int lastHitTick = -1000;
	static Vec3d pendingAim;
	static int pendingTick;

	/** Recent particles: [x, y, z, tick] by signature. */
	record Seen(String sig, Vec3d pos, int tick, int id) {
	}

	static final ArrayDeque<Seen> particles = new ArrayDeque<>();
	static final Map<String, Integer> votes = new HashMap<>();

	// ------------------------------------------------------------------ setup

	static void init() {
		file = FabricLoader.getInstance().getConfigDir().resolve("anvil.json");
		load();
		ClientTickEvents.END_CLIENT_TICK.register(Anvil::tick);
		UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
			if (world.isClient() && learning && hand == Hand.MAIN_HAND) {
				learnUse(player, hit);
			}
			return ActionResult.PASS;
		});
		AttackBlockCallback.EVENT.register((player, world, hand, pos, dir) -> {
			if (world.isClient() && learning && st == St.IDLE) {
				learnHit();
			}
			return ActionResult.PASS;
		});
		ClientCommandRegistrationCallback.EVENT.register((d, access) -> d.register(literal("anvil")
				.executes(ctx -> status())
				.then(literal("start").executes(ctx -> start(0))
						.then(argument("count", IntegerArgumentType.integer(1, 10000)).executes(ctx -> start(IntegerArgumentType.getInteger(ctx, "count")))))
				.then(literal("stop").executes(ctx -> {
					stop("Stopped.");
					return 1;
				}))
				.then(literal("status").executes(ctx -> status()))
				.then(literal("debug").executes(ctx -> {
					debug = !debug;
					say("Debug messages " + (debug ? "on" : "off") + ".", Formatting.YELLOW);
					return 1;
				}))
				.then(literal("learn").executes(ctx -> {
					learning = true;
					votes.clear();
					say("Learning: do one round by hand. Right-click the anvil with your tongs, pick the item, hit the bullseyes with the hammer,"
							+ " pick it up with empty tongs, right-click the cauldron and put it in the chest. /anvil learn stop when done.", Formatting.AQUA);
					return 1;
				}).then(literal("stop").executes(ctx -> {
					learning = false;
					save();
					say("Stopped learning.", Formatting.GREEN);
					return status();
				})))
				.then(literal("set")
						.then(literal("anvil").executes(ctx -> setLooked("anvil")))
						.then(literal("cauldron").executes(ctx -> setLooked("cauldron")))
						.then(literal("chest").executes(ctx -> setLooked("chest")))
						.then(literal("stand").executes(ctx -> {
							ClientPlayerEntity me = MinecraftClient.getInstance().player;
							config.stand = new double[]{me.getX(), me.getY(), me.getZ()};
							save();
							say("I'll stand here to use the anvil.", Formatting.GREEN);
							return 1;
						}))
						.then(literal("tab").then(argument("name", StringArgumentType.greedyString()).executes(ctx -> {
							config.tab = StringArgumentType.getString(ctx, "name").toLowerCase(Locale.ROOT).trim();
							save();
							return status();
						})))
						.then(literal("item").then(argument("name", StringArgumentType.greedyString()).executes(ctx -> {
							config.item = StringArgumentType.getString(ctx, "name").toLowerCase(Locale.ROOT).trim();
							save();
							return status();
						})))
						.then(literal("hammer").then(argument("name", StringArgumentType.greedyString()).executes(ctx -> {
							config.hopper = StringArgumentType.getString(ctx, "name").toLowerCase(Locale.ROOT).trim();
							save();
							return status();
						})))
						.then(literal("metal").then(argument("per", IntegerArgumentType.integer(1, 64)).executes(ctx -> {
							config.metalPer = IntegerArgumentType.getInteger(ctx, "per");
							save();
							return status();
						})))
						.then(literal("store").then(argument("every", IntegerArgumentType.integer(1, 64)).executes(ctx -> {
							config.storeEvery = IntegerArgumentType.getInteger(ctx, "every");
							save();
							return status();
						})))
						.then(literal("hits").then(argument("n", IntegerArgumentType.integer(0, 50)).executes(ctx -> {
							config.maxHits = IntegerArgumentType.getInteger(ctx, "n");
							save();
							return status();
						})))
						.then(literal("delay").then(argument("ticks", IntegerArgumentType.integer(0, 200)).executes(ctx -> {
							config.clickDelay = IntegerArgumentType.getInteger(ctx, "ticks");
							save();
							return status();
						})))
						.then(literal("bullseye").then(literal("auto").executes(ctx -> {
							config.bullseye = null;
							save();
							return status();
						}))))));
	}

	static void load() {
		try {
			if (Files.exists(file)) {
				Config c = GSON.fromJson(Files.readString(file), Config.class);
				if (c != null) {
					config = c;
				}
			}
		} catch (Exception e) {
			System.err.println("[Anvil] bad config: " + e);
		}
	}

	static void save() {
		try {
			Files.writeString(file, GSON.toJson(config));
		} catch (Exception e) {
			System.err.println("[Anvil] can't save config: " + e);
		}
	}

	static void say(String s, Formatting f) {
		MinecraftClient c = MinecraftClient.getInstance();
		if (c.player != null) {
			c.player.sendMessage(Text.literal("[Anvil] " + s).formatted(f), false);
		}
	}

	static String lower(ItemStack s) {
		return s.isEmpty() ? "" : Blacksmith.name(s).toLowerCase(Locale.ROOT);
	}

	/** Name plus lore, lower case. */
	static String fullText(ItemStack s) {
		if (s.isEmpty()) {
			return "";
		}
		StringBuilder b = new StringBuilder(lower(s));
		net.minecraft.component.type.LoreComponent lore = s.get(net.minecraft.component.DataComponentTypes.LORE);
		if (lore != null) {
			for (Text t : lore.lines()) {
				b.append('\n').append(t.getString().toLowerCase(Locale.ROOT));
			}
		}
		return b.toString();
	}

	/** The slot to click in the Item Hopper: by name first, then by lore; menu slots before your own. */
	static Slot hopperSlot(MinecraftClient c) {
		ScreenHandler h = c.player.currentScreenHandler;
		PlayerInventory inv = c.player.getInventory();
		for (int pass = 0; pass < 4; pass++) {
			for (Slot s : h.slots) {
				if (!s.hasStack() || (s.inventory == inv) != (pass >= 2)) {
					continue;
				}
				String t = pass % 2 == 0 ? lower(s.getStack()) : fullText(s.getStack());
				if (t.contains(config.hopper)) {
					return s;
				}
			}
		}
		return null;
	}

	/** True when the open screen is the Item Hopper. */
	static boolean inHopper(MinecraftClient c) {
		if (!screenOpen(c)) {
			return false;
		}
		if (title(c).contains("hopper") || c.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HopperScreen) {
			return true;
		}
		ScreenHandler h = c.player.currentScreenHandler;
		for (Slot s : h.slots) {
			if (s.inventory != c.player.getInventory() && s.hasStack() && lower(s.getStack()).contains(config.hopper)) {
				return true;
			}
		}
		return false;
	}

	/** Names of what's in the open menu, for when something can't be found. */
	static String menuItems(MinecraftClient c) {
		StringBuilder b = new StringBuilder();
		for (Slot s : c.player.currentScreenHandler.slots) {
			if (s.inventory != c.player.getInventory() && s.hasStack()) {
				String n = Blacksmith.name(s.getStack());
				if (!n.isBlank() && b.indexOf(n) < 0) {
					b.append(b.length() == 0 ? "" : ", ").append(n);
				}
			}
		}
		return b.length() == 0 ? "nothing" : b.toString();
	}

	static BlockPos pos(int[] a) {
		return a == null ? null : new BlockPos(a[0], a[1], a[2]);
	}

	static Vec3d vec(double[] a) {
		return a == null ? null : new Vec3d(a[0], a[1], a[2]);
	}

	static int status() {
		say(String.format(Locale.ROOT, "anvil %s, cauldron %s, chest %s | menu: \"%s\" > \"%s\" > \"%s\" | %d metal each, store every %d, click delay %d ticks, max hits %d (0 = all) | bullseye: %s%s",
				config.anvil == null ? "not set" : pos(config.anvil).toShortString(),
				config.cauldron == null ? "not set" : pos(config.cauldron).toShortString(),
				config.chest == null ? "not set" : pos(config.chest).toShortString(),
				config.tab, config.item, config.hopper, config.metalPer, config.storeEvery, config.clickDelay, config.maxHits,
				config.bullseye == null ? "auto" : config.bullseye, st == St.IDLE ? "" : " | running: " + st.name().toLowerCase(Locale.ROOT)), Formatting.YELLOW);
		return 1;
	}

	static int setLooked(String what) {
		MinecraftClient c = MinecraftClient.getInstance();
		if (!(c.crosshairTarget instanceof BlockHitResult b) || b.getType() != HitResult.Type.BLOCK) {
			say("Look at the " + what + " first.", Formatting.RED);
			return 0;
		}
		set(what, b.getBlockPos(), b.getPos());
		return 1;
	}

	static void set(String what, BlockPos p, Vec3d aim) {
		int[] a = {p.getX(), p.getY(), p.getZ()};
		int[] old = switch (what) {
			case "anvil" -> config.anvil;
			case "cauldron" -> config.cauldron;
			default -> config.chest;
		};
		boolean same = java.util.Arrays.equals(old, a);
		double[] v = {aim.x, aim.y, aim.z};
		switch (what) {
			case "anvil" -> {
				config.anvil = a;
				config.anvilAim = v;
			}
			case "cauldron" -> {
				config.cauldron = a;
				config.cauldronAim = v;
			}
			default -> config.chest = a;
		}
		save();
		if (!same) {
			say("The " + what + " is at " + p.toShortString() + ".", Formatting.GREEN);
		}
	}

	// ------------------------------------------------------------------ learning

	static void learnUse(PlayerEntity player, BlockHitResult hit) {
		MinecraftClient c = MinecraftClient.getInstance();
		BlockState s = c.world.getBlockState(hit.getBlockPos());
		ItemStack held = player.getMainHandStack();
		if (s.getBlock() instanceof AbstractCauldronBlock) {
			set("cauldron", hit.getBlockPos(), hit.getPos());
		} else if (s.getBlock() instanceof ChestBlock || s.getBlock() instanceof BarrelBlock) {
			set("chest", hit.getBlockPos(), hit.getPos());
		} else if (Blacksmith.tongsLike(held) && metalIn(held) > 0) {
			set("anvil", hit.getBlockPos(), hit.getPos()); // the anvil is what you right-click with metal in your tongs
		}
	}

	/** You hit something during the minigame: whatever was closest to your crosshair is the bullseye. */
	static void learnHit() {
		MinecraftClient c = MinecraftClient.getInstance();
		ClientPlayerEntity p = c.player;
		if (p == null || config.anvil == null || !lower(p.getMainHandStack()).contains("hammer")) {
			return;
		}
		Vec3d eye = p.getEyePos(), look = p.getRotationVec(1f);
		String best = null;
		double bd = 0.06; // within ~3.5 degrees of the crosshair
		for (Seen s : candidates(c, 12)) {
			Vec3d to = s.pos().subtract(eye);
			double len = to.length();
			if (len < 0.1) {
				continue;
			}
			double ang = Math.acos(Math.max(-1, Math.min(1, to.dotProduct(look) / len)));
			if (ang < bd) {
				bd = ang;
				best = s.sig();
			}
		}
		if (best == null) {
			say("Hit noted, but nothing bullseye-like was under your crosshair.", Formatting.GRAY);
			return;
		}
		int n = votes.merge(best, 1, Integer::sum);
		String top = votes.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
		if (!top.equals(config.bullseye)) {
			config.bullseye = top;
			save();
		}
		say("Bullseye looks like " + best + " (" + n + " hit" + (n == 1 ? "" : "s") + ")", Formatting.AQUA);
	}

	// ------------------------------------------------------------------ bullseye detection

	/** Called (main thread) for every particle the server sends. */
	public static void onParticle(ParticleS2CPacket pk) {
		if (config.anvil == null) {
			return;
		}
		Vec3d at = new Vec3d(pk.getX(), pk.getY(), pk.getZ());
		if (!nearAnvil(at)) {
			return;
		}
		String sig = "p:" + Registries.PARTICLE_TYPE.getId(pk.getParameters().getType());
		particles.addLast(new Seen(sig, at, tick, -1));
		while (particles.size() > 200) {
			particles.removeFirst();
		}
	}

	static boolean nearAnvil(Vec3d at) {
		BlockPos a = pos(config.anvil);
		Vec3d mid = config.anvilAim != null ? vec(config.anvilAim) : Vec3d.ofCenter(a);
		return Math.abs(at.x - mid.x) < 2.2 && Math.abs(at.z - mid.z) < 2.2 && at.y > a.getY() - 0.5 && at.y < a.getY() + 2.5;
	}

	/** Particle types that are just the hot metal glowing / smoking, never the bullseye. */
	static final Set<String> NOT_BULLSEYE = Set.of("p:minecraft:smoke", "p:minecraft:large_smoke", "p:minecraft:flame", "p:minecraft:small_flame",
			"p:minecraft:lava", "p:minecraft:dripping_lava", "p:minecraft:falling_lava", "p:minecraft:campfire_cosy_smoke",
			"p:minecraft:campfire_signal_smoke", "p:minecraft:soul_fire_flame", "p:minecraft:block", "p:minecraft:block_crumble",
			"p:minecraft:item", "p:minecraft:splash", "p:minecraft:bubble", "p:minecraft:cloud", "p:minecraft:poof");

	/** Possible bullseyes around the anvil: recent particles and small entities. */
	static List<Seen> candidates(MinecraftClient c, int maxAge) {
		List<Seen> out = new ArrayList<>();
		for (Seen s : particles) {
			if (tick - s.tick() <= maxAge) {
				out.add(s);
			}
		}
		BlockPos a = pos(config.anvil);
		Box box = new Box(a).expand(2.2, 0, 2.2).stretch(0, 2.5, 0).stretch(0, -0.5, 0);
		for (Entity e : c.world.getOtherEntities(c.player, box)) {
			if (e instanceof PlayerEntity || e instanceof ItemEntity) {
				continue;
			}
			String sig = "e:" + Registries.ENTITY_TYPE.getId(e.getType());
			ItemStack shown = displayed(e);
			if (shown != null) {
				sig += ":" + (shown.isEmpty() ? "empty" : Registries.ITEM.getId(shown.getItem()).toString());
				net.minecraft.util.Identifier model = shown.isEmpty() ? null : shown.get(net.minecraft.component.DataComponentTypes.ITEM_MODEL);
				if (model != null && !model.toString().equals(Registries.ITEM.getId(shown.getItem()).toString())) {
					sig += "|" + model;
				}
			}
			out.add(new Seen(sig, e.getBoundingBox().getCenter(), tick, e.getId()));
		}
		return out;
	}

	/** The item an item display shows (found by reflection so it doesn't depend on the method's name). */
	static ItemStack displayed(Entity e) {
		if (!(e instanceof net.minecraft.entity.decoration.DisplayEntity.ItemDisplayEntity)) {
			return null;
		}
		try {
			for (java.lang.reflect.Method m : e.getClass().getDeclaredMethods()) {
				if (m.getParameterCount() == 0 && m.getReturnType() == ItemStack.class) {
					m.setAccessible(true);
					return (ItemStack) m.invoke(e);
				}
			}
		} catch (Throwable ignored) {
		}
		return null;
	}

	/** The bullseye to hit now, or null. */
	static Seen bullseye(MinecraftClient c) {
		Seen best = null;
		boolean thereStill = false;
		for (Seen s : candidates(c, 8)) {
			if (config.bullseye != null) {
				// exact match; a bullseye learned before models were noted matches any model of that item
				if (!s.sig().equals(config.bullseye) && !(s.sig().startsWith(config.bullseye + "|") && !config.bullseye.contains("|"))) {
					continue;
				}
			} else if (!s.sig().startsWith("p:") || NOT_BULLSEYE.contains(s.sig())) {
				// unlearned: a particle that isn't smoke/flame, or a text display
				if (!s.sig().equals("e:minecraft:text_display")) {
					continue;
				}
			}
			if (s.id() >= 0 && seenIds.add(s.id())) {
				dbg("new bullseye #" + s.id() + " at " + xyz(s.pos()));
			}
			if (wasHit(s)) {
				thereStill = true;
				continue; // already hit this one: each bullseye gets one click
			}
			if (best == null || s.tick() > best.tick()) {
				best = s;
			}
		}
		if (blockedSpot != null) {
			if (thereStill) {
				goneTicks = 0;
				if (tick - lastHitTick > 20) {
					dbg("bullseye at " + xyz(blockedSpot) + " still there 1s after the hit: the hit missed, hitting it again");
					blockedSpot = null; // the click didn't count: allow another
				}
			} else if (++goneTicks >= 3) {
				dbg("bullseye at " + xyz(blockedSpot) + " gone");
				blockedSpot = null; // that bullseye is gone
			}
		}
		return best;
	}

	// ------------------------------------------------------------------ running

	/** How many to make this run (0 = until the metal runs out). */
	static int batch;

	static int start(int count) {
		MinecraftClient c = MinecraftClient.getInstance();
		if (config.anvil == null || config.cauldron == null) {
			say("Set the anvil and cauldron first: /anvil learn (do one round), or look at each and /anvil set anvil | cauldron | chest.", Formatting.RED);
			return 0;
		}
		learning = false;
		made = 0;
		batch = count;
		walkTicks = 0;
		go(St.OPEN);
		say("Started" + (count > 0 ? ", making " + count : "") + ". /anvil stop to stop.", Formatting.GREEN);
		return 1;
	}

	static void stop(String why) {
		MinecraftClient c = MinecraftClient.getInstance();
		boolean was = st != St.IDLE;
		st = St.IDLE;
		if (c.options != null) {
			Blacksmith.release(c);
			keysUp(c);
		}
		if (was && c.player != null && c.currentScreen instanceof HandledScreen<?> && !(c.currentScreen instanceof InventoryScreen)) {
			c.player.closeHandledScreen();
		}
		if (was && why != null) {
			say(why, Formatting.YELLOW);
		}
	}

	static void go(St s) {
		st = s;
		ticks = 0;
		tries = 0;
		clickedAt = -1;
		lastP = null;
		still = 0;
	}

	static boolean screenOpen(MinecraftClient c) {
		return c.currentScreen instanceof HandledScreen<?> && !(c.currentScreen instanceof InventoryScreen);
	}

	static String title(MinecraftClient c) {
		return c.currentScreen == null ? "" : c.currentScreen.getTitle().getString().toLowerCase(Locale.ROOT);
	}

	static void lookAt(ClientPlayerEntity p, Vec3d t) {
		Vec3d eye = p.getEyePos();
		double dx = t.x - eye.x, dy = t.y - eye.y, dz = t.z - eye.z;
		p.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
		p.setPitch((float) Math.max(-90, Math.min(90, -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz))))));
	}

	/** Right-clicks the block at pos, aiming at aim, with what's in your hand. */
	static void use(MinecraftClient c, BlockPos pos, Vec3d aim) {
		ClientPlayerEntity p = c.player;
		lookAt(p, aim);
		Vec3d eye = p.getEyePos();
		BlockHitResult hit = c.world.raycast(new RaycastContext(eye, eye.add(aim.subtract(eye).multiply(1.05)),
				RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
		if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(pos)) {
			hit = new BlockHitResult(aim, Direction.UP, pos, false);
		}
		c.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
		p.swingHand(Hand.MAIN_HAND);
	}

	// ------------------------------------------------------------------ simple walking
	// Straight lines only: walk forward right up against the anvil, back up until level with the chest,
	// turn to it, step in, deposit, step back, turn to the anvil, walk forward again.

	static Vec3d lastP;
	static int still;
	/** The line from the anvil back toward where you came from (horizontal, unit length). */
	static Vec3d axis;
	static double lastPerp;

	static void keysUp(MinecraftClient c) {
		c.options.forwardKey.setPressed(false);
		c.options.backKey.setPressed(false);
		c.options.sneakKey.setPressed(false);
		c.options.jumpKey.setPressed(false);
	}

	/** True once you've been stuck in place for a few ticks while walking. */
	static boolean stalled(ClientPlayerEntity p) {
		Vec3d now = new Vec3d(p.getX(), 0, p.getZ());
		if (lastP != null && now.distanceTo(lastP) < 0.01) {
			still++;
		} else {
			still = 0;
		}
		lastP = now;
		return still >= 5;
	}

	static void face(ClientPlayerEntity p, Vec3d t) {
		p.setYaw((float) (Math.toDegrees(Math.atan2(t.z - p.getZ(), t.x - p.getX())) - 90.0));
	}

	static Vec3d anvilCenter() {
		return Vec3d.ofCenter(pos(config.anvil));
	}

	/** Walks straight at the anvil until up against it. True once there. */
	static boolean approach(MinecraftClient c) {
		ClientPlayerEntity p = c.player;
		Vec3d a = anvilCenter();
		lookAt(p, anvilAim());
		double h = Math.hypot(a.x - p.getX(), a.z - p.getZ());
		if (h < 0.8 || stalled(p)) {
			keysUp(c);
			return true;
		}
		c.options.forwardKey.setPressed(true);
		return false;
	}

	/** How far back from the anvil along the line, and how far off to the side of it. */
	static double along(ClientPlayerEntity p) {
		Vec3d a = anvilCenter();
		return (p.getX() - a.x) * axis.x + (p.getZ() - a.z) * axis.z;
	}

	static double perp(ClientPlayerEntity p) {
		Vec3d a = anvilCenter();
		double dx = p.getX() - a.x, dz = p.getZ() - a.z;
		return Math.abs(dx * axis.z - dz * axis.x);
	}

	static Vec3d anvilAim() {
		return config.anvilAim != null ? vec(config.anvilAim) : Vec3d.ofCenter(pos(config.anvil)).add(0, 0.5, 0);
	}

	static Vec3d cauldronAim() {
		return config.cauldronAim != null ? vec(config.cauldronAim) : Vec3d.ofCenter(pos(config.cauldron)).add(0, 0.5, 0);
	}

	/** Holds the first inventory item matching. False if there's none. */
	static boolean holdItem(MinecraftClient c, Blacksmith.Match m) {
		int i = Blacksmith.findInv(c.player.getInventory(), m);
		if (i < 0) {
			return false;
		}
		if (i != c.player.getInventory().getSelectedSlot()) {
			Blacksmith.hold(c, i);
		}
		return true;
	}

	/** Plain tongs (not crucible tongs), going by the name only. */
	static boolean plainTongs(ItemStack s) {
		return Blacksmith.tongsLike(s) && !lower(s).contains("crucible");
	}

	/** How much metal the tongs hold: "(Cast Iron x64)" in the name, or "x64" anywhere in the name or lore. */
	static int metalIn(ItemStack s) {
		int n = Blacksmith.count(s);
		if (n > 0) {
			return n;
		}
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("x\\s*(\\d+)").matcher(lower(s));
		if (m.find()) {
			return Integer.parseInt(m.group(1));
		}
		net.minecraft.component.type.LoreComponent lore = s.get(net.minecraft.component.DataComponentTypes.LORE);
		if (lore != null) {
			for (Text t : lore.lines()) {
				m = java.util.regex.Pattern.compile("x\\s*(\\d+)").matcher(t.getString().toLowerCase(Locale.ROOT));
				if (m.find()) {
					return Integer.parseInt(m.group(1));
				}
			}
		}
		return 0;
	}

	static boolean hasMetal(ItemStack s) {
		return plainTongs(s) && metalIn(s) >= config.metalPer;
	}

	static boolean isMade(ItemStack s) {
		String n = lower(s);
		return !s.isEmpty() && n.contains(config.item) && !n.contains("tongs");
	}

	static int madeCount(PlayerInventory inv) {
		return Blacksmith.countInv(inv, Anvil::isMade);
	}

	static boolean hasNamed(MinecraftClient c, String text) {
		for (Slot s : c.player.currentScreenHandler.slots) {
			if (s.inventory != c.player.getInventory() && s.hasStack() && lower(s.getStack()).contains(text)) {
				return true;
			}
		}
		return false;
	}

	/** Clicks the first slot (outside your inventory) whose item name contains text. */
	static boolean clickNamed(MinecraftClient c, String text) {
		ScreenHandler h = c.player.currentScreenHandler;
		PlayerInventory inv = c.player.getInventory();
		for (Slot s : h.slots) {
			if (s.inventory == inv || !s.hasStack()) {
				continue;
			}
			if (lower(s.getStack()).contains(text)) {
				Blacksmith.click(c, h, s.id, 0, SlotActionType.PICKUP);
				return true;
			}
		}
		return false;
	}

	static void tick(MinecraftClient c) {
		tick++;
		while (!particles.isEmpty() && tick - particles.peekFirst().tick() > 40) {
			particles.removeFirst();
		}
		if (st == St.IDLE) {
			return;
		}
		if (c.player == null || c.world == null) {
			stop(null);
			return;
		}
		ClientPlayerEntity p = c.player;
		PlayerInventory inv = p.getInventory();
		ticks++;
		switch (st) {
			case OPEN -> {
				if (ticks == 1 && screenOpen(c)) {
					p.closeHandledScreen(); // a leftover screen from before
					ticks = 0;
					return;
				}
				if (ticks == 1) {
					if (batch > 0 && made >= batch) {
						if (config.chest != null && madeCount(inv) > 0) {
							go(St.STORE_WALK); // put the last ones away first
							return;
						}
						stop("Done: made " + made + ".");
						return;
					}
					if (config.chest != null && madeCount(inv) >= config.storeEvery) {
						go(St.STORE_WALK);
						return;
					}
					if (!holdItem(c, Anvil::hasMetal)) {
						if (config.chest != null && madeCount(inv) > 0) {
							go(St.STORE_WALK);
							return;
						}
						StringBuilder seen = new StringBuilder();
						for (int i = 0; i < 36; i++) {
							ItemStack t = inv.getStack(i);
							if (Blacksmith.tongsLike(t)) {
								seen.append(seen.length() == 0 ? "" : ", ").append(Blacksmith.name(t)).append(" = ").append(metalIn(t));
							}
						}
						stop("Done: no tongs with " + config.metalPer + "+ metal left (" + made + " made). Tongs I see: "
								+ (seen.length() == 0 ? "none" : seen));
						return;
					}
					return;
				}
				if (ticks == 2) {
					if (!approach(c)) {
						ticks = 1; // get up against the anvil first
						if (++walkTicks > 400) {
							stop("Stopped: couldn't get to the anvil.");
						}
					} else {
						walkTicks = 0;
						lookAt(p, anvilAim());
					}
					return;
				}
				if (ticks == 3) {
					use(c, pos(config.anvil), anvilAim());
					return;
				}
				if (screenOpen(c) && ticks > 3) {
					go(inHopper(c) ? St.HOPPER : St.MENU_TAB);
					return;
				}
				if (ticks > 40) {
					if (++tries > 3) {
						stop("Stopped: the anvil menu didn't open.");
						return;
					}
					ticks = 2;
				}
			}
			case MENU_TAB -> {
				if (!screenOpen(c)) {
					go(St.OPEN);
					return;
				}
				int d = Math.max(config.clickDelay, 4);
				if (ticks < d) {
					return; // let the menu fill in
				}
				if (inHopper(c)) {
					go(St.HOPPER);
					return;
				}
				if (hasNamed(c, config.item)) {
					go(St.MENU_ITEM); // on the right page: click it after the delay
					return;
				}
				if (clickedAt < 0) {
					if (!clickNamed(c, config.tab)) {
						if (ticks > d + 40) {
							stop("Stopped: no \"" + config.tab + "\" tab in the anvil menu. It has: " + menuItems(c) + " (/anvil set tab <name>)");
						}
						return;
					}
					clickedAt = ticks;
					return;
				}
				if (ticks - clickedAt > d + 60) {
					stop("Stopped: no \"" + config.item + "\" after opening the \"" + config.tab + "\" tab. It has: " + menuItems(c)
							+ " (/anvil set item <name>)");
				}
			}
			case MENU_ITEM -> {
				if (!screenOpen(c)) {
					go(St.START_HIT); // it closed by itself: the metal is on the anvil
					return;
				}
				if (inHopper(c)) {
					go(St.HOPPER);
					return;
				}
				int d = Math.max(config.clickDelay, 4);
				if (ticks == d || (clickedAt >= 0 && ticks - clickedAt == d + 60)) {
					if (!clickNamed(c, config.item)) {
						stop("Stopped: no \"" + config.item + "\" in the anvil menu. It has: " + menuItems(c) + " (/anvil set item <name>)");
						return;
					}
					tries++;
					clickedAt = ticks;
					return;
				}
				if (tries >= 2 && ticks - clickedAt > d + 60) {
					stop("Stopped: picking \"" + config.item + "\" didn't do anything.");
				}
			}
			case HOPPER -> {
				if (!screenOpen(c)) {
					go(St.START_HIT);
					return;
				}
				int d = Math.max(config.clickDelay, 4);
				if (ticks < d) {
					return; // let the hopper fill in
				}
				Slot m = hopperSlot(c);
				if (clickedAt < 0) {
					if (m == null) {
						if (ticks > d + 60) {
							stop("Stopped: no \"" + config.hopper + "\" in the Item Hopper. It has: " + menuItems(c)
									+ " (/anvil set hammer <name>)");
						}
						return;
					}
					Blacksmith.click(c, p.currentScreenHandler, m.id, 0, SlotActionType.PICKUP);
					clickedAt = ticks;
					return;
				}
				int since = ticks - clickedAt;
				if (m != null && since >= d + 20 && tries < 2) {
					tries++; // still there: the click got lost, try again
					Blacksmith.click(c, p.currentScreenHandler, m.id, 0, SlotActionType.PICKUP);
					clickedAt = ticks;
					return;
				}
				if (since > d + 40) {
					p.closeHandledScreen();
					go(St.START_HIT);
				}
			}
			case START_HIT -> {
				if (screenOpen(c)) {
					p.closeHandledScreen();
					return;
				}
				if (ticks == 2 && !holdItem(c, s -> lower(s).contains("hammer"))) {
					stop("Stopped: you need a hammer.");
					return;
				}
				if (ticks == 3 && !approach(c)) {
					ticks = 2;
					return;
				}
				if (ticks == 4) {
					lookAt(p, anvilAim());
					return;
				}
				if (ticks == 6) {
					lookAt(p, anvilAim());
					KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(c.options.attackKey.getBoundKeyTranslationKey()));
					hits = 0;
					lastSeenBullseye = tick;
					pendingAim = null;
					lastHitAt = null;
					hitIds.clear();
					seenIds.clear();
					blockedSpot = null;
					go(St.GAME);
				}
			}
			case GAME -> tickGame(c);
			case PICKUP -> {
				if (ticks == 2 && !holdItem(c, s -> plainTongs(s) && metalIn(s) == 0)) {
					stop("Stopped: you need an empty pair of tongs to pick it up.");
					return;
				}
				if (ticks == 3 && !approach(c)) {
					ticks = 2;
					return;
				}
				if (ticks == 5) {
					use(c, pos(config.anvil), anvilAim());
				}
				if (ticks == 15) {
					go(St.QUENCH);
				}
			}
			case QUENCH -> {
				if (ticks == 2) {
					use(c, pos(config.cauldron), cauldronAim());
				}
				if (ticks == 25) {
					made++;
					go(St.OPEN);
				}
			}
			case STORE_WALK -> {
				// back away from the anvil (still facing it) until level with the chest
				Vec3d an = anvilCenter(), ch = Vec3d.ofCenter(pos(config.chest));
				if (ticks == 1) {
					double dx = p.getX() - an.x, dz = p.getZ() - an.z, l = Math.hypot(dx, dz);
					axis = l < 0.01 ? new Vec3d(1, 0, 0) : new Vec3d(dx / l, 0, dz / l);
				}
				face(p, an);
				double want = (ch.x - an.x) * axis.x + (ch.z - an.z) * axis.z;
				if (along(p) >= want - 0.1 || stalled(p) || ticks > 300) {
					keysUp(c);
					go(St.STORE_FWD);
					return;
				}
				c.options.backKey.setPressed(true);
			}
			case STORE_FWD -> {
				// turn to the chest and step up to it if it's out of reach
				Vec3d ch = Vec3d.ofCenter(pos(config.chest));
				lookAt(p, ch.add(0, 0.3, 0));
				if (p.getEyePos().distanceTo(ch) <= 3.0 || stalled(p) || ticks > 300) {
					keysUp(c);
					go(St.STORE_OPEN);
					return;
				}
				c.options.forwardKey.setPressed(true);
			}
			case STORE_OPEN -> {
				if (screenOpen(c)) {
					go(St.STORE_MOVE);
					return;
				}
				if (ticks == 2) {
					use(c, pos(config.chest), Vec3d.ofCenter(pos(config.chest)).add(0, 0.3, 0));
				}
				if (ticks > 40) {
					if (++tries > 3) {
						stop("Stopped: the chest didn't open.");
						return;
					}
					ticks = 1;
				}
			}
			case STORE_MOVE -> {
				if (!screenOpen(c)) {
					go(St.STORE_RETURN);
					return;
				}
				if (ticks < 4 || ticks % 2 != 0) {
					return;
				}
				ScreenHandler h = p.currentScreenHandler;
				for (Slot s : h.slots) {
					if (s.inventory == inv && s.hasStack() && isMade(s.getStack())) {
						Blacksmith.click(c, h, s.id, 0, SlotActionType.QUICK_MOVE);
						return;
					}
				}
				p.closeHandledScreen();
				if (madeCount(inv) > 0) {
					stop("Stopped: the chest is full.");
					return;
				}
				go(St.STORE_RETURN);
			}
			case STORE_RETURN -> {
				// still facing the chest, back up onto the line to the anvil (if needed)
				if (screenOpen(c)) {
					p.closeHandledScreen();
					return;
				}
				if (axis == null) {
					go(St.OPEN);
					return;
				}
				face(p, Vec3d.ofCenter(pos(config.chest)));
				double off = perp(p);
				boolean worse = ticks > 4 && off > lastPerp + 0.01;
				lastPerp = off;
				if (off <= 0.25 || worse || stalled(p) || ticks > 200) {
					keysUp(c);
					go(St.OPEN); // turns to the anvil and walks forward
					return;
				}
				c.options.backKey.setPressed(true);
			}
			default -> {
			}
		}
	}

	/** Hits each bullseye: turn to it on one tick, click on the next (so the server has the new aim first). */
	static void tickGame(MinecraftClient c) {
		ClientPlayerEntity p = c.player;
		if (pendingAim != null) {
			if (tick - pendingTick >= 1) {
				lookAt(p, pendingAim);
				KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(c.options.attackKey.getBoundKeyTranslationKey()));
				hits++;
				dbg("hit " + hits + " at " + xyz(pendingAim) + " (#" + pendingId + "), crosshair on "
						+ (c.crosshairTarget == null ? "nothing" : c.crosshairTarget.getType().name().toLowerCase(Locale.ROOT)));
				blockedSpot = pendingAim;
				goneTicks = 0;
				if (pendingId >= 0) {
					hitIds.put(pendingId, pendingAim);
				}
				lastHitAt = pendingAim;
				lastHitTick = tick;
				pendingAim = null;
			}
			return;
		}
		boolean capped = config.maxHits > 0 && hits >= config.maxHits;
		Seen b = capped ? null : bullseye(c);
		if (capped && tick - lastHitTick > 30) {
			go(St.PICKUP);
			return;
		}
		if (b != null) {
			lastSeenBullseye = tick;
			if (tick - lastHitTick >= 6) {
				pendingAim = b.pos();
				pendingId = b.id();
				pendingTick = tick;
				lookAt(p, b.pos());
			}
			return;
		}
		// finished: no bullseye for a while after hitting some (or none ever showed up)
		if ((hits > 0 && tick - lastSeenBullseye > 50) || ticks > 600) {
			dbg("minigame over: " + hits + " hits, no bullseye for 2.5s");
			if (hits == 0) {
				say("No bullseyes showed up. Do /anvil learn and hit them yourself once so I can see what they are.", Formatting.YELLOW);
			}
			go(St.PICKUP);
		}
	}
}
