package dev.blacksmith;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * Blacksmith bot for the server's blacksmith plugin.
 *
 * The loop: craft raw iron / coal blocks into items, keep every crucible furnace topped up with raw iron and coal,
 * take filled crucible tongs out of a furnace when it's ready, pour them into empty molds one by one (3 uses each),
 * move on to the next furnace, and once the molds are full pick the cast metal up with tongs (one metal per pair
 * of tongs). Tongs that reach x64 go in the chest, and a fresh empty pair comes out.
 *
 * The furnace screen is a plugin menu, so the slot numbers aren't known in advance. Instead "/smith learn" watches
 * you do one round by hand and remembers: which furnaces you open, which slot you put raw iron and coal in, which
 * slot gives you filled crucible tongs, which molds you right-click, and the chest you put full tongs in.
 */
public final class Blacksmith implements ClientModInitializer {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Random RNG = new Random();

	// ===================================================================== config

	public static final class Mold {
		double x, y, z;
		/** An entity (the plugin's mold model) rather than a block. */
		boolean entity;
		String type;
		/** 0 = empty, 1 = filled, 2 = skipped (unreachable / no mold there) until filledAt. Saved, so it survives restarts. */
		int state;
		long filledAt;
		/** "cast iron" or "steel" (slag sets into cast iron), or null when not known. */
		String metal;
		transient int fails;
		/** Tongs already tried on a mold of unknown metal ("cast iron", "steel", "empty"). */
		transient java.util.Set<String> tried = new java.util.HashSet<>();

		Vec3d pos() {
			return new Vec3d(x, y, z);
		}
	}

	public static final class Furnace {
		int x, y, z;
		transient long readyAt;
		transient int fails;
		/** Crucible tongs taken out of this furnace that still have to go back into it. */
		transient int owed;
		transient long blockedUntil;
		/** Gets a full stack of raw iron and coal on its next visit (at the start, and once every furnace has run out). */
		transient boolean needsStock;
		/** Seen with no raw iron or no coal left and too little metal in the bars to fill a crucible. */
		transient boolean out;

		BlockPos pos() {
			return new BlockPos(x, y, z);
		}
	}

	public static final class Config {
		List<Furnace> furnaces = new ArrayList<>();
		int[] chest;
		List<Mold> molds = new ArrayList<>();
		String furnaceTitle;
		int oreSlot = -1, fuelSlot = -1;
		/** Furnace slots that give filled crucible tongs (one per metal: cast iron, slag, steel). */
		List<Integer> metalSlots = new ArrayList<>();
		/** You have to hold empty crucible tongs on the cursor when clicking the metal slot. */
		boolean metalNeedsEmptyCrucible;
		/** The item crucible tongs are made from (normal tongs are a different one). */
		String crucibleId;
		/** Item model of the crucible tongs, to tell them from normal tongs when both say "Tongs (Steel x2)". */
		String crucibleModel;
		/** Item id and full look of plain "Tongs" and of "Tongs (Crucible)", learned when seen. */
		String plainId, plainSig, crucibleSig;
		/** Looks (sig) seen on normal tongs (after picking metal up from a mold) and on crucible tongs (taken from a furnace). */
		List<String> plainSigs = new ArrayList<>(), crucibleSigs = new ArrayList<>();
		String oreItem = "minecraft:raw_iron", fuelItem = "minecraft:coal";
		String oreBlock = "minecraft:raw_iron_block", fuelBlock = "minecraft:coal_block";
		int waitSeconds = 25;
		int coolSeconds = 8;
		/** Take the metal out before adding raw iron when a furnace bar is over this ("Steel: 27.00"). */
		double metalFirstAbove = 3;
		int target = 64;
		/** Top a furnace's raw iron / coal back up when it has fewer than this. */
		int topUpBelow = 40;
		double reach = 3.2;
		/** Ticks between clicks in the furnace menu (20 = 1 second). */
		int clickDelay = 20;
	}

	private static Config config = new Config();
	private static Path configFile;
	private static KeyBinding toggleKey;

	// ===================================================================== items

	static String name(ItemStack s) {
		return s == null || s.isEmpty() ? "" : s.getName().getString().trim();
	}

	static String id(ItemStack s) {
		return Registries.ITEM.getId(s.getItem()).toString();
	}

	static String model(ItemStack s) {
		Identifier m = s.get(DataComponentTypes.ITEM_MODEL);
		return m != null ? m.toString() : id(s);
	}

	private static final Pattern FILL = Pattern.compile("\\(([^()]*?)\\s*x\\s*(\\d+)\\)\\s*$");

	/** The number in "Tongs (Cast Iron x12)", 0 if there's none (empty tongs). */
	static int count(ItemStack s) {
		Matcher m = FILL.matcher(name(s));
		return m.find() ? Integer.parseInt(m.group(2)) : 0;
	}

	/** "cast iron", "steel", "slag"... from the name, or null if empty. */
	static String metal(ItemStack s) {
		Matcher m = FILL.matcher(name(s));
		return m.find() ? m.group(1).trim().toLowerCase(Locale.ROOT) : null;
	}

	/** Slag sets into cast iron in the mold. */
	static String moldMetal(String metal) {
		return metal != null && metal.contains("slag") ? "cast iron" : metal;
	}

	static boolean tongsLike(ItemStack s) {
		return !s.isEmpty() && name(s).toLowerCase(Locale.ROOT).contains("tongs");
	}

	/** The furnace's "Fill Crucible Tongs" button (the X box at the bottom right). */
	static boolean isFillSlot(ItemStack s) {
		if (s.isEmpty() || tongsLike(s) && !name(s).toLowerCase(Locale.ROOT).startsWith("fill")) {
			return false;
		}
		for (String l : lines(s)) {
			String n = l.toLowerCase(Locale.ROOT);
			if (n.contains("fill") && n.contains("crucible")) {
				return true;
			}
		}
		return false;
	}

	/** The item name and its lore lines. */
	static List<String> lines(ItemStack st) {
		List<String> out = new ArrayList<>();
		if (st.isEmpty()) {
			return out;
		}
		out.add(name(st));
		net.minecraft.component.type.LoreComponent lore = st.get(DataComponentTypes.LORE);
		if (lore != null) {
			for (Text t : lore.lines()) {
				out.add(t.getString());
			}
		}
		return out;
	}

	/** Everything about how an item looks: id, model and custom model data. */
	static String sig(ItemStack s) {
		return id(s) + "|" + model(s) + "|" + s.get(DataComponentTypes.CUSTOM_MODEL_DATA);
	}

	/** Remembers what plain "Tongs" and "Tongs (Crucible)" are made of, to tell them apart later. */
	static void learnTongs(ItemStack s) {
		if (!tongsLike(s)) {
			return;
		}
		String n = name(s).toLowerCase(Locale.ROOT).trim();
		if (n.equals("tongs")) {
			if (config.plainId == null) {
				config.plainId = id(s);
			}
			learnTongs(s, false);
		} else if (n.contains("crucible") && !n.startsWith("fill")) {
			if (config.crucibleId == null) {
				config.crucibleId = id(s);
			}
			learnTongs(s, true);
		}
	}

	/** Remembers this look as crucible tongs or as normal tongs (from where they were found, so it's certain). */
	static void learnTongs(ItemStack s, boolean crucible) {
		if (!tongsLike(s) || isFillSlot(s)) {
			return;
		}
		if (config.plainSigs == null) {
			config.plainSigs = new ArrayList<>();
		}
		if (config.crucibleSigs == null) {
			config.crucibleSigs = new ArrayList<>();
		}
		String sg = sig(s);
		List<String> mine = crucible ? config.crucibleSigs : config.plainSigs;
		List<String> other = crucible ? config.plainSigs : config.crucibleSigs;
		if (!mine.contains(sg)) {
			mine.add(sg);
			dbg("learned what " + (crucible ? "crucible" : "normal") + " tongs look like: " + name(s) + " = " + sg
					+ (other.contains(sg) ? " (the same as the other kind! going by name)" : ""));
			save();
		}
	}

	/**
	 * Crucible tongs: "Tongs (Crucible)" when empty, but "Tongs (Steel x3)" when filled, the same kind of name as
	 * normal tongs with ingots. So they're told apart by the item they're made from (learned from "Tongs (Crucible)",
	 * an iron hoe on this server).
	 */
	static boolean isCrucible(ItemStack s) {
		if (!tongsLike(s) || isFillSlot(s)) {
			return false;
		}
		String n = name(s).toLowerCase(Locale.ROOT);
		if (n.trim().equals("tongs")) {
			learnTongs(s);
			return false;
		}
		if (count(s) > 3) {
			return false; // plain empty tongs, or more than a crucible holds (x3): normal tongs
		}
		if (n.contains("crucible")) {
			learnTongs(s);
			return true;
		}
		String cid = config.crucibleId != null ? config.crucibleId : "minecraft:iron_hoe";
		if (config.plainId != null && !config.plainId.equals(cid)) {
			return id(s).equals(cid); // plain and crucible tongs are different items: that decides it
		}
		// "Tongs (Cast Iron x1)" can be either kind: go by the looks learned from where each kind came from
		String sg = sig(s);
		boolean plain = config.plainSigs != null && config.plainSigs.contains(sg);
		boolean cruc = config.crucibleSigs != null && config.crucibleSigs.contains(sg);
		if (plain != cruc) {
			return cruc;
		}
		String extra = (model(s) + " " + s.get(DataComponentTypes.CUSTOM_DATA)).toLowerCase(Locale.ROOT);
		if (extra.contains("crucible")) {
			return true;
		}
		for (String l : lines(s)) {
			if (l.toLowerCase(Locale.ROOT).contains("crucible")) {
				return true;
			}
		}
		return false; // not seen coming out of a furnace: normal tongs
	}

	static boolean isTongs(ItemStack s) {
		return tongsLike(s) && !isCrucible(s);
	}

	static boolean isFilledCrucible(ItemStack s) {
		return isCrucible(s) && count(s) > 0;
	}

	static boolean isItem(ItemStack s, String idOrName) {
		if (s.isEmpty() || idOrName == null) {
			return false;
		}
		return id(s).equals(idOrName) || name(s).equalsIgnoreCase(idOrName);
	}

	// ===================================================================== learning

	private static boolean learning;
	private static BlockPos lastBlock;
	private static String lastTitle;

	private static final class Click {
		int slot, button, containerSize;
		SlotActionType type;
		ItemStack cursorBefore, slotBefore;
		String title;
		int dueTick;
		int filledBefore;
	}

	private static final List<Click> pendingClicks = new ArrayList<>();
	private static boolean botClicking;

	private static final class Use {
		ItemStack held;
		int heldSlot;
		Vec3d pos;
		boolean entity;
		String type;
		int dueTick;
	}

	private static final List<Use> pendingUses = new ArrayList<>();
	private static int tickCount;

	/** Called by the mixin for every inventory click. */
	public static void onClickSlot(int syncId, int slot, int button, SlotActionType type) {
		SmithTable.onClickSlot(syncId, slot, button, type);
		if (!learning || botClicking) {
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
		Click k = new Click();
		k.slot = slot;
		k.button = button;
		k.type = type;
		k.containerSize = h.slots.size() - 36;
		k.cursorBefore = h.getCursorStack().copy();
		k.slotBefore = slot >= 0 && slot < h.slots.size() ? h.getSlot(slot).getStack().copy() : ItemStack.EMPTY;
		k.title = hs.getTitle().getString();
		k.dueTick = tickCount + 4;
		k.filledBefore = countFilledInPlayerSection(h, k.containerSize);
		pendingClicks.add(k);
	}

	static int countFilledInPlayerSection(ScreenHandler h, int containerSize) {
		int n = 0;
		for (int s = containerSize; s < h.slots.size(); s++) {
			ItemStack st = h.getSlot(s).getStack();
			if (tongsLike(st) && count(st) > 0 && count(st) <= 3) {
				n++;
			}
		}
		return n;
	}

	private static void learnTick(MinecraftClient c) {
		for (int i = pendingClicks.size() - 1; i >= 0; i--) {
			Click k = pendingClicks.get(i);
			if (tickCount < k.dueTick) {
				continue;
			}
			pendingClicks.remove(i);
			judgeClick(c, k);
		}
		for (int i = pendingUses.size() - 1; i >= 0; i--) {
			Use u = pendingUses.get(i);
			if (tickCount < u.dueTick) {
				continue;
			}
			pendingUses.remove(i);
			judgeUse(c, u);
		}
	}

	private static void judgeClick(MinecraftClient c, Click k) {
		if (!(c.currentScreen instanceof HandledScreen<?> hs)) {
			return;
		}
		ScreenHandler h = hs.getScreenHandler();
		boolean inContainer = k.slot >= 0 && k.slot < k.containerSize;
		String before = name(k.cursorBefore).toLowerCase(Locale.ROOT);
		if (inContainer && !k.cursorBefore.isEmpty() && isItem(k.cursorBefore, config.oreItem)) {
			config.oreSlot = k.slot;
			furnaceSeen(k.title);
			note("raw iron goes in slot " + k.slot);
			return;
		}
		if (inContainer && !k.cursorBefore.isEmpty() && isItem(k.cursorBefore, config.fuelItem)) {
			config.fuelSlot = k.slot;
			furnaceSeen(k.title);
			note("coal goes in slot " + k.slot);
			return;
		}
		ItemStack cur = h.getCursorStack();
		boolean gotOnCursor = tongsLike(cur) && count(cur) > 0 && !(tongsLike(k.cursorBefore) && count(k.cursorBefore) > 0);
		boolean gotInInventory = countFilledInPlayerSection(h, k.containerSize) > k.filledBefore;
		if (inContainer && (gotOnCursor || gotInInventory)) {
			if (!config.metalSlots.contains(k.slot)) {
				config.metalSlots.add(k.slot);
			}
			config.metalNeedsEmptyCrucible = tongsLike(k.cursorBefore);
			ItemStack got = gotOnCursor ? cur : null;
			if (got == null) {
				for (int s = k.containerSize; s < h.slots.size(); s++) {
					ItemStack st = h.getSlot(s).getStack();
					if (tongsLike(st) && count(st) > 0 && count(st) <= 3) {
						got = st;
					}
				}
			}
			if (got != null) {
				config.crucibleModel = model(got);
			}
			furnaceSeen(k.title);
			note("filled crucible tongs come from slot " + k.slot + (config.metalNeedsEmptyCrucible ? " (clicked with empty crucible tongs)" : ""));
			return;
		}
		// full tongs going into a chest
		boolean fullTongsIn = (inContainer && tongsLike(k.cursorBefore) && count(k.cursorBefore) >= Math.min(32, config.target))
				|| (!inContainer && k.type == SlotActionType.QUICK_MOVE && tongsLike(k.slotBefore) && count(k.slotBefore) >= Math.min(32, config.target));
		if (fullTongsIn && lastBlock != null && !isFurnace(lastBlock)) {
			config.chest = new int[]{lastBlock.getX(), lastBlock.getY(), lastBlock.getZ()};
			note("the chest for full tongs is at " + lastBlock.toShortString());
		}
	}

	private static boolean isFurnace(BlockPos p) {
		for (Furnace f : config.furnaces) {
			if (f.pos().equals(p)) {
				return true;
			}
		}
		return false;
	}

	private static void furnaceSeen(String title) {
		config.furnaceTitle = title;
		if (lastBlock != null && !isFurnace(lastBlock)) {
			Furnace f = new Furnace();
			f.x = lastBlock.getX();
			f.y = lastBlock.getY();
			f.z = lastBlock.getZ();
			config.furnaces.add(f);
			note("crucible furnace " + config.furnaces.size() + " at " + lastBlock.toShortString());
		}
		save();
	}

	private static void judgeUse(MinecraftClient c, Use u) {
		ItemStack now = c.player.getInventory().getStack(u.heldSlot);
		boolean changed = !name(now).equals(name(u.held)) || now.isEmpty();
		if (!changed) {
			return;
		}
		for (Mold m : config.molds) {
			if (m.pos().squaredDistanceTo(u.pos) < 0.25) {
				return; // already known
			}
		}
		Mold m = new Mold();
		m.x = u.pos.x;
		m.y = u.pos.y;
		m.z = u.pos.z;
		m.entity = u.entity;
		m.type = u.type;
		config.molds.add(m);
		if (isFilledCrucible(u.held) && config.crucibleModel == null) {
			config.crucibleModel = model(u.held);
		}
		note("mold " + config.molds.size());
		save();
	}

	private static void note(String s) {
		MinecraftClient c = MinecraftClient.getInstance();
		if (c.player != null) {
			c.player.sendMessage(Text.literal("[Blacksmith] learned: " + s).formatted(Formatting.AQUA), false);
		}
	}

	// ===================================================================== bot state

	private enum Task { NONE, SERVICE, POUR, COLLECT, DEPOSIT, CRAFT }

	private static boolean running;
	private static Task task = Task.NONE;
	private static int stage;
	private static int wait;
	private static int timer;
	private static Furnace curFurnace;
	private static boolean wantMetal;
	/** This visit: metal is being taken before topping up (a bar was over the limit), and whether it's been done. */
	private static boolean metalFirst, metalTaken;
	/** When this furnace visit's menu opened, and how many top-up clicks it has made (to stop a click loop). */
	private static long visitStart;
	private static int topUpClicks, takeClicks, fillClicks, passes, heldAtOpen;
	private static boolean fillPressed;
	private static final java.util.Set<Integer> refused = new java.util.HashSet<>();
	private static final Pattern BAR = Pattern.compile("^\\s*([A-Za-z][A-Za-z ]*?)\\s*:\\s*(\\d+(?:\\.\\d+)?)\\s*$");

	/** The fullest metal bar in an open furnace ("Steel: 27.00"), from the item names or lore in its slots. */
	/**
	 * The number on the bottom slot of each metal bar ("Slag: 0.42"), i.e. what you see hovering over the bottom of
	 * the bar. There's always a little residue, so a furnace counts as used up when these are all under 1.
	 */
	static List<Double> bottomBars(ScreenHandler h) {
		List<Double> out = new ArrayList<>();
		int size = h.slots.size() - 36;
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getStack();
			if (!isBar(st)) {
				continue;
			}
			int below = slotBelow(h, i);
			if (below >= 0 && isBar(h.getSlot(below).getStack())) {
				continue; // not the bottom of its bar
			}
			Matcher m = BAR.matcher(name(st));
			if (m.find()) {
				out.add(Double.parseDouble(m.group(2)));
			}
		}
		return out;
	}

	static double fullestBar(ScreenHandler h) {
		double best = 0;
		int size = h.slots.size() - 36;
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getStack();
			if (st.isEmpty()) {
				continue;
			}
			List<String> lines = new ArrayList<>();
			lines.add(name(st));
			net.minecraft.component.type.LoreComponent lore = st.get(DataComponentTypes.LORE);
			if (lore != null) {
				for (Text t : lore.lines()) {
					lines.add(t.getString());
				}
			}
			for (String l : lines) {
				Matcher m = BAR.matcher(l);
				if (m.find()) {
					best = Math.max(best, Double.parseDouble(m.group(2)));
				}
			}
		}
		return best;
	}
	private static int metalIdx;
	private static Mold curMold;
	private static int heldSlot;
	private static String heldName;
	private static int heldCount;
	private static String status = "";
	private static Vec3d lastPos;
	private static int stuckTicks;
	private static String craftWhat;
	private static int craftLeft;

	static boolean debug;

	/** Blocks with the same state as ref, at the same height, within 24 blocks. */
	static List<BlockPos> sameBlocks(MinecraftClient c, BlockPos ref) {
		List<BlockPos> out = new ArrayList<>();
		net.minecraft.block.BlockState want = c.world.getBlockState(ref);
		for (int dx = -24; dx <= 24; dx++) {
			for (int dz = -24; dz <= 24; dz++) {
				BlockPos b = ref.add(dx, 0, dz);
				if (c.world.getBlockState(b).equals(want)) {
					out.add(b);
				}
			}
		}
		return out;
	}

	static String xyz(Vec3d v) {
		return String.format(Locale.ROOT, "%.1f %.1f %.1f", v.x, v.y, v.z);
	}

	/** What's in an open furnace: "slot: item" for each filled furnace slot. */
	static String furnaceSummary(ScreenHandler h) {
		if (h == null) {
			return "?";
		}
		StringBuilder b = new StringBuilder();
		int size = h.slots.size() - 36;
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getStack();
			if (!st.isEmpty()) {
				b.append(b.length() == 0 ? "" : ", ").append(i).append(": ").append(name(st));
				if (st.getCount() > 1) {
					b.append(" x").append(st.getCount());
				}
			}
		}
		return b.length() == 0 ? "empty" : b.toString();
	}

	/** A metal bar slot ("Steel: 27.00"). */
	static boolean isBar(ItemStack st) {
		return !st.isEmpty() && BAR.matcher(name(st)).find();
	}

	/** The furnace slot drawn right below another one on screen (same column, next row down), or -1. */
	static int slotBelow(ScreenHandler h, int slot) {
		int size = h.slots.size() - 36;
		if (slot < 0 || slot >= size) {
			return -1;
		}
		net.minecraft.screen.slot.Slot a = h.getSlot(slot);
		int best = -1, by = Integer.MAX_VALUE;
		for (int i = 0; i < size; i++) {
			net.minecraft.screen.slot.Slot b = h.getSlot(i);
			if (b.x == a.x && b.y > a.y && b.y < by) {
				by = b.y;
				best = i;
			}
		}
		return best;
	}

	/** The coal slot: the one right below the raw iron slot. Falls back to the learned one. */
	static int coalSlot(ScreenHandler h) {
		int size = h.slots.size() - 36;
		for (int i = 0; i < size; i++) {
			if (i != config.oreSlot && isItem(h.getSlot(i).getStack(), config.fuelItem)) {
				if (config.fuelSlot != i) {
					dbg("coal slot is " + i + " (it already has coal in it)");
					config.fuelSlot = i;
					save();
				}
				return i; // the furnace already has coal there
			}
		}
		int below = slotBelow(h, config.oreSlot);
		if (below >= 0 && !isBar(h.getSlot(below).getStack()) && !isFillSlot(h.getSlot(below).getStack())) {
			if (config.fuelSlot != below) {
				dbg("coal slot is " + below + " (right below the raw iron slot " + config.oreSlot + ")");
				config.fuelSlot = below;
				save();
			}
			return below;
		}
		return config.fuelSlot;
	}

	/** The crucible slots: the dark slots under the three metal bars, plus learned ones and any holding crucible tongs. */
	static List<Integer> crucibleSlots(ScreenHandler h) {
		int size = h.slots.size() - 36;
		List<Integer> out = new ArrayList<>();
		for (int i = 0; i < size; i++) {
			if (!isBar(h.getSlot(i).getStack())) {
				continue;
			}
			int j = i;
			while (j >= 0 && isBar(h.getSlot(j).getStack())) {
				j = slotBelow(h, j); // a bar can be several slots tall
			}
			if (j >= 0 && j != config.oreSlot && !isFillSlot(h.getSlot(j).getStack()) && !out.contains(j)) {
				ItemStack st = h.getSlot(j).getStack();
				if (st.isEmpty() || tongsLike(st)) {
					out.add(j);
				}
			}
		}
		for (int i = 0; i < size; i++) {
			if (!out.contains(i) && (isCrucible(h.getSlot(i).getStack()) || config.metalSlots.contains(i) && h.getSlot(i).getStack().isEmpty())) {
				out.add(i);
			}
		}
		out.remove((Integer) config.oreSlot);
		out.remove((Integer) coalSlot(h));
		return out;
	}

	/** Tongs in a furnace's crucible slot (under the bars) are always crucible tongs, whatever they look like. */
	static boolean inFurnaceCrucible(ScreenHandler h, int i) {
		ItemStack st = h.getSlot(i).getStack();
		if (!tongsLike(st) || isFillSlot(st) || name(st).trim().equalsIgnoreCase("tongs")) {
			return false;
		}
		if (isCrucible(st)) {
			return true;
		}
		if (isBar(st) || i == config.oreSlot) {
			return false;
		}
		// right below a bar, or a slot that gave filled crucible tongs before
		int size = h.slots.size() - 36;
		for (int j = 0; j < size; j++) {
			if (isBar(h.getSlot(j).getStack())) {
				int k = j;
				while (k >= 0 && isBar(h.getSlot(k).getStack())) {
					k = slotBelow(h, k);
				}
				if (k == i) {
					return true;
				}
			}
		}
		return config.metalSlots.contains(i);
	}

	static int fillButton(ScreenHandler h) {
		int size = h.slots.size() - 36;
		for (int i = size - 1; i >= 0; i--) {
			if (isFillSlot(h.getSlot(i).getStack())) {
				return i;
			}
		}
		return -1;
	}

	private static String lastPlan = "";

	/** Debug line for a plan decision, only when it changes (so waiting doesn't spam). */
	static void dbgPlan(String m) {
		if (!m.equals(lastPlan)) {
			lastPlan = m;
			dbg("plan: " + m);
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
			c.player.sendMessage(Text.literal("[Blacksmith] " + s).formatted(f), false);
		}
	}

	static void fail(String s) {
		say(s, Formatting.RED);
		stop();
	}

	static void stop() {
		running = false;
		task = Task.NONE;
		MinecraftClient c = MinecraftClient.getInstance();
		release(c);
		if (c.player != null && c.currentScreen instanceof HandledScreen<?>) {
			c.player.closeHandledScreen();
		}
	}

	static void release(MinecraftClient c) {
		c.options.forwardKey.setPressed(false);
		c.options.jumpKey.setPressed(false);
	}

	/** Ticks to wait between clicks in the furnace menu (the server drops clicks that come too fast). */
	private static int menuWait() {
		return Math.max(2, config.clickDelay) + human(0, 4);
	}

	private static int human(int min, int max) {
		return min + RNG.nextInt(Math.max(1, max - min + 1));
	}

	// ===================================================================== inventory helpers (no screen open)

	/** Player inventory index (0-8 hotbar, 9-35 main) of the first stack matching, or -1. */
	interface Match {
		boolean test(ItemStack s);
	}

	static int findInv(PlayerInventory inv, Match m) {
		int sel = inv.getSelectedSlot();
		if (m.test(inv.getStack(sel))) {
			return sel;
		}
		for (int i = 0; i < 36; i++) {
			if (m.test(inv.getStack(i))) {
				return i;
			}
		}
		return -1;
	}

	static int countInv(PlayerInventory inv, Match m) {
		int n = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack s = inv.getStack(i);
			if (m.test(s)) {
				n += s.getCount();
			}
		}
		return n;
	}

	/** Puts inventory index i in your hand. Returns the hotbar slot now holding it. */
	static int hold(MinecraftClient c, int i) {
		PlayerInventory inv = c.player.getInventory();
		if (i < 9) {
			inv.setSelectedSlot(i);
			return i;
		}
		int hb = inv.getSelectedSlot();
		botClicking = true;
		c.interactionManager.clickSlot(c.player.playerScreenHandler.syncId, i, hb, SlotActionType.SWAP, c.player);
		botClicking = false;
		return hb;
	}

	static void click(MinecraftClient c, ScreenHandler h, int slot, int button, SlotActionType type) {
		botClicking = true;
		c.interactionManager.clickSlot(h.syncId, slot, button, type, c.player);
		botClicking = false;
	}

	// ===================================================================== moving and looking

	static boolean turn(ClientPlayerEntity p, Vec3d target, float maxStep) {
		Vec3d eye = p.getEyePos();
		double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
		float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
		float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
		float dyaw = MathHelper.wrapDegrees(yaw - p.getYaw()), dpitch = pitch - p.getPitch();
		float step = maxStep * (0.7f + RNG.nextFloat() * 0.6f);
		p.setYaw(p.getYaw() + MathHelper.clamp(dyaw, -step, step));
		p.setPitch(MathHelper.clamp(p.getPitch() + MathHelper.clamp(dpitch, -step, step), -90, 90));
		return Math.abs(dyaw) < 3 && Math.abs(dpitch) < 3;
	}

	/** Walks towards a point until within reach. True once there. */
	static boolean walkTo(MinecraftClient c, Vec3d g, double reach) {
		ClientPlayerEntity p = c.player;
		double dx = g.x - p.getX(), dz = g.z - p.getZ();
		double d = Math.hypot(dx, dz);
		double dyEye = g.y - p.getEyeY();
		if (d <= reach && Math.abs(dyEye) < reach + 1) {
			release(c);
			stuckTicks = 0;
			return true;
		}
		float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
		float dyaw = MathHelper.wrapDegrees(yaw - p.getYaw());
		p.setYaw(p.getYaw() + MathHelper.clamp(dyaw, -20f, 20f));
		p.setPitch(p.getPitch() + MathHelper.clamp(15f - p.getPitch(), -8f, 8f));
		c.options.forwardKey.setPressed(Math.abs(dyaw) < 50);
		Vec3d now = new Vec3d(p.getX(), p.getY(), p.getZ());
		if (lastPos != null && now.squaredDistanceTo(lastPos) < 0.0004 && c.options.forwardKey.isPressed()) {
			if (++stuckTicks > 10 && p.isOnGround()) {
				p.jump();
				stuckTicks = 0;
			}
		} else {
			stuckTicks = 0;
		}
		lastPos = now;
		return false;
	}

	static Entity moldEntity(MinecraftClient c, Mold m) {
		Box box = new Box(m.x - 0.75, m.y - 0.75, m.z - 0.75, m.x + 0.75, m.y + 0.75, m.z + 0.75);
		Entity best = null;
		double bd = 1e9;
		for (Entity e : c.world.getOtherEntities(c.player, box)) {
			if (m.type != null && !Registries.ENTITY_TYPE.getId(e.getType()).toString().equals(m.type)) {
				continue;
			}
			double d = e.getBoundingBox().getCenter().squaredDistanceTo(m.pos());
			if (d < bd) {
				bd = d;
				best = e;
			}
		}
		return best;
	}

	static Vec3d moldAim(MinecraftClient c, Mold m) {
		if (m.entity) {
			Entity e = moldEntity(c, m);
			if (e != null) {
				return e.getBoundingBox().getCenter();
			}
		}
		return m.entity ? m.pos() : Vec3d.ofCenter(BlockPos.ofFloored(m.pos())).add(0, 0.4, 0);
	}

	/** Right-clicks a mold with what's in your hand. */
	static boolean useMold(MinecraftClient c, Mold m) {
		ClientPlayerEntity p = c.player;
		if (m.entity) {
			Entity e = moldEntity(c, m);
			if (e == null) {
				return false;
			}
			EntityHitResult hit = new EntityHitResult(e, e.getBoundingBox().getCenter());
			ActionResult r = c.interactionManager.interactEntityAtLocation(p, e, hit, Hand.MAIN_HAND);
			if (!r.isAccepted()) {
				r = c.interactionManager.interactEntity(p, e, Hand.MAIN_HAND);
			}
			p.swingHand(Hand.MAIN_HAND);
			return true;
		}
		BlockPos bp = BlockPos.ofFloored(m.pos());
		c.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(Vec3d.ofCenter(bp).add(0, 0.5, 0), Direction.UP, bp, false));
		p.swingHand(Hand.MAIN_HAND);
		return true;
	}

	static void openBlock(MinecraftClient c, BlockPos bp) {
		ClientPlayerEntity p = c.player;
		Vec3d eye = p.getEyePos();
		Vec3d center = Vec3d.ofCenter(bp);
		Vec3d d = eye.subtract(center);
		Direction side = Direction.getFacing(d);
		Vec3d hitPos = center.add(side.getOffsetX() * 0.5, side.getOffsetY() * 0.5, side.getOffsetZ() * 0.5);
		c.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(hitPos, side, bp, false));
		p.swingHand(Hand.MAIN_HAND);
	}

	// ===================================================================== planning

	static long now() {
		return System.currentTimeMillis();
	}

	static Mold nextEmptyMold(MinecraftClient c) {
		Mold best = null;
		double bd = 1e18;
		Vec3d me = c.player.getEyePos();
		for (Mold m : config.molds) {
			if (m.state == 2 && now() >= m.filledAt) {
				m.state = 0;
			}
			if (m.state == 0) {
				double d = m.pos().squaredDistanceTo(me);
				if (d < bd) {
					bd = d;
					best = m;
				}
			}
		}
		return best;
	}

	static Mold nextCoolMold(MinecraftClient c, String metal) {
		Mold best = null;
		double bd = 1e18;
		Vec3d me = c.player.getEyePos();
		long t = now();
		for (Mold m : config.molds) {
			if (m.state == 1 && t >= m.filledAt + config.coolSeconds * 1000L
					&& (metal == null || m.metal == null || m.metal.equals(metal))) {
				double d = m.pos().squaredDistanceTo(me);
				if (d < bd) {
					bd = d;
					best = m;
				}
			}
		}
		return best;
	}

	/** Furnaces still to visit in the current round (all ready furnaces, one after another along the row). */
	private static final List<Furnace> round = new ArrayList<>();

	/** Metal held in filled crucible tongs (each unit fills one mold). */
	static int filledUnits(PlayerInventory inv) {
		int n = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack st = inv.getStack(i);
			n += isFilledCrucible(st) ? count(st) : 0;
		}
		return n;
	}

	static int emptyMolds() {
		int n = 0;
		for (Mold m : config.molds) {
			n += m.state == 0 ? 1 : 0;
		}
		return n;
	}

	/** Picking up every filled mold in one round (starts once no mold is empty). */
	private static boolean collecting;

	static boolean anyFull() {
		for (Mold m : config.molds) {
			if (m.state == 1) {
				return true;
			}
		}
		return false;
	}

	static Furnace nextReadyFurnace(MinecraftClient c) {
		Furnace best = null;
		double bd = 1e18;
		Vec3d me = c.player.getEyePos();
		long t = now();
		for (Furnace f : config.furnaces) {
			if (t >= f.readyAt) {
				double d = Vec3d.ofCenter(f.pos()).squaredDistanceTo(me);
				if (d < bd) {
					bd = d;
					best = f;
				}
			}
		}
		return best;
	}

	private static void plan(MinecraftClient c) {
		PlayerInventory inv = c.player.getInventory();
		// 1. full tongs go in the chest
		if (findInv(inv, s -> isTongs(s) && count(s) >= config.target) >= 0) {
			if (config.chest == null) {
				fail("Tongs are full but no chest is set. Put one pair of full tongs in the chest during /smith learn, or look at it and /smith set chest.");
				return;
			}
			dbgPlan("tongs are full: to the chest");
			start(Task.DEPOSIT, "Putting full tongs in the chest");
			return;
		}
		boolean haveFilled = findInv(inv, Blacksmith::isFilledCrucible) >= 0;
		Mold empty = nextEmptyMold(c);
		// 2. every mold is filled: go round and pick them all up in one go (fewer trips than one at a time)
		if (empty == null && !collecting && anyFull()) {
			collecting = true;
			dbg("all molds are filled: picking them all up");
		}
		if (collecting) {
			Mold cool = nextCoolMold(c, null);
			if (cool != null) {
				curMold = cool;
				dbgPlan("pick up " + (cool.metal == null ? "metal (not sure which)" : cool.metal) + " at " + xyz(cool.pos()));
				start(Task.COLLECT, "Picking up cast metal");
				return;
			}
			if (anyFull()) {
				status = "Waiting for molds to cool";
				dbgPlan("waiting for molds to cool before picking them up");
				release(c);
				wait = 10;
				return;
			}
			collecting = false;
			dbg("all molds picked up");
			empty = nextEmptyMold(c);
		}
		// 3. a furnace round in progress: go on to the next furnace in the row before pouring
		if (!round.isEmpty()) {
			int units = filledUnits(inv), molds = emptyMolds();
			if (units >= molds) {
				dbg("enough metal for all " + molds + " empty molds (" + units + "): ending the furnace round");
				round.clear();
			} else {
				Furnace nf = round.remove(0);
				if (needCraft(inv)) {
					round.add(0, nf);
					return;
				}
				curFurnace = nf;
				wantMetal = true;
				dbgPlan("furnace round: " + nf.pos().toShortString() + " (" + round.size() + " more after this)");
				start(Task.SERVICE, "Furnace round (" + (round.size() + 1) + " left)");
				return;
			}
		}
		// 4. pour filled crucible tongs into empty molds
		if (haveFilled && empty != null) {
			curMold = empty;
			dbgPlan("pour into the mold at " + xyz(empty.pos()));
			start(Task.POUR, "Pouring into a mold");
			return;
		}
		// 4. put empty crucible tongs back into the furnace they came from
		Furnace back = haveFilled ? null : owedFurnace(c, inv);
		if (back != null) {
			curFurnace = back;
			dbgPlan("put " + back.owed + " crucible tongs back in the furnace at " + back.pos().toShortString());
			wantMetal = empty != null;
			start(Task.SERVICE, "Putting crucible tongs back");
			return;
		}
		// 5. get metal from a ready furnace while there are empty molds
		Furnace f = nextReadyFurnace(c);
		if (!haveFilled && empty != null && f != null) {
			if (needCraft(inv)) {
				return;
			}
			// visit every ready furnace one after another along the row, nearest first
			round.clear();
			List<Furnace> left = new ArrayList<>();
			for (Furnace o : config.furnaces) {
				if (now() >= o.readyAt) {
					left.add(o);
				}
			}
			Vec3d at = c.player.getEyePos();
			while (!left.isEmpty()) {
				Furnace best = null;
				double bd = 1e18;
				for (Furnace o : left) {
					double d = Vec3d.ofCenter(o.pos()).squaredDistanceTo(at);
					if (d < bd) {
						bd = d;
						best = o;
					}
				}
				left.remove(best);
				round.add(best);
				at = Vec3d.ofCenter(best.pos());
			}
			Furnace first = round.remove(0);
			curFurnace = first;
			dbgPlan("furnace round of " + (round.size() + 1) + " (of " + config.furnaces.size() + " furnaces), starting at " + first.pos().toShortString());
			wantMetal = true;
			start(Task.SERVICE, "Furnace round (" + (round.size() + 1) + " left)");
			return;
		}
		status = haveFilled ? "Waiting for molds to cool" : "Waiting for the furnaces";
		dbgPlan(status.toLowerCase(Locale.ROOT) + (empty == null ? " (no empty molds)" : "") + (f == null ? " (no furnace ready)" : ""));
		release(c);
		wait = 10;
	}

	/** Crafts blocks into raw iron / coal if you're low. True if it started crafting. */
	private static boolean needCraft(PlayerInventory inv) {
		int ore = countInv(inv, s -> isItem(s, config.oreItem));
		int fuel = countInv(inv, s -> isItem(s, config.fuelItem));
		if (ore < 16 && findInv(inv, s -> isItem(s, config.oreBlock)) >= 0) {
			craftWhat = config.oreBlock;
			craftLeft = 7;
			start(Task.CRAFT, "Crafting raw iron blocks into raw iron");
			return true;
		}
		if (fuel < 16 && findInv(inv, s -> isItem(s, config.fuelBlock)) >= 0) {
			craftWhat = config.fuelBlock;
			craftLeft = 7;
			start(Task.CRAFT, "Crafting coal blocks into coal");
			return true;
		}
		return false;
	}

	private static void start(Task t, String what) {
		task = t;
		stage = 0;
		timer = 0;
		metalIdx = 0;
		status = what;
	}

	private static void done(int pause) {
		task = Task.NONE;
		wait = pause;
	}

	// ===================================================================== tasks

	private static void tickBot(MinecraftClient c) {
		if (c.player == null || c.world == null) {
			stop();
			return;
		}
		if (tickCount % 20 == 0 && !status.isEmpty()) {
			c.player.sendMessage(Text.literal("Blacksmith: " + status).formatted(Formatting.GOLD), true);
		}
		if (wait > 0) {
			wait--;
			return;
		}
		timer++;
		switch (task) {
			case NONE -> plan(c);
			case SERVICE -> tickService(c);
			case POUR -> tickPour(c);
			case COLLECT -> tickCollect(c);
			case DEPOSIT -> tickDeposit(c);
			case CRAFT -> tickCraft(c);
		}
	}

	private static ScreenHandler openHandler(MinecraftClient c) {
		if (c.currentScreen instanceof HandledScreen<?> hs && hs.getScreenHandler().slots.size() > 36) {
			return hs.getScreenHandler();
		}
		return null;
	}

	private static void closeScreen(MinecraftClient c) {
		if (c.currentScreen instanceof HandledScreen<?>) {
			c.player.closeHandledScreen();
		}
	}

	/** Puts the cursor stack into the player part of an open container. False if there's no room. */
	private static boolean stow(MinecraftClient c, ScreenHandler h, boolean preferHotbar) {
		ItemStack cur = h.getCursorStack();
		if (cur.isEmpty()) {
			return true;
		}
		int size = h.slots.size() - 36;
		int target = -1;
		if (preferHotbar) {
			for (int s = size + 27; s < size + 36 && target < 0; s++) {
				if (h.getSlot(s).getStack().isEmpty()) {
					target = s;
				}
			}
		}
		for (int s = size; s < size + 36 && target < 0; s++) {
			ItemStack st = h.getSlot(s).getStack();
			if (ItemStack.areItemsAndComponentsEqual(st, cur) && st.getCount() < st.getMaxCount()) {
				target = s;
			}
		}
		for (int s = size; s < size + 36 && target < 0; s++) {
			if (h.getSlot(s).getStack().isEmpty()) {
				target = s;
			}
		}
		if (target < 0) {
			return false;
		}
		click(c, h, target, 0, SlotActionType.PICKUP);
		return true;
	}

	/** Tops a furnace slot up from the player part. True if it clicked something. */
	private static boolean topUp(MinecraftClient c, ScreenHandler h, int slot, String item) {
		int size = h.slots.size() - 36;
		if (slot < 0 || slot >= size) {
			return false;
		}
		ItemStack in = h.getSlot(slot).getStack();
		ItemStack cur = h.getCursorStack();
		if (!cur.isEmpty()) {
			if (isItem(cur, item) && (in.isEmpty() || (isItem(in, item) && in.getCount() < in.getMaxCount()))) {
				click(c, h, slot, 0, SlotActionType.PICKUP);
				return true;
			}
			if (!isItem(cur, item) && (isItem(cur, config.oreItem) || isItem(cur, config.fuelItem))) {
				return false; // the other top-up's item (coal while doing raw iron): leave it for that one
			}
			return stow(c, h, false);
		}
		// a full stack in every furnace, then none until all of them have used theirs up (then a full stack in each again)
		boolean begin = curFurnace != null && curFurnace.needsStock;
		if (!in.isEmpty() && !isItem(in, item) || in.getCount() >= in.getMaxCount() || !begin && !filling.contains(slot)) {
			return false;
		}
		filling.add(slot);
		for (int s = size; s < size + 36; s++) {
			if (isItem(h.getSlot(s).getStack(), item)) {
				click(c, h, s, 0, SlotActionType.PICKUP);
				return true;
			}
		}
		return false;
	}

	/** Furnace slots being filled up to a full stack this visit. */
	private static final java.util.Set<Integer> filling = new java.util.HashSet<>();

	private static void tickService(MinecraftClient c) {
		Furnace f = curFurnace;
		if (stage >= 2 && stage <= 5 && now() - visitStart > 30000 + 1500L * config.clickDelay) {
			// something keeps bouncing back (the server refusing a slot): give up on this furnace for a bit
			ScreenHandler h = openHandler(c);
			if (h != null && !h.getCursorStack().isEmpty() && now() - visitStart < 32000 + 1500L * config.clickDelay && stow(c, h, false)) {
				wait = 4;
				return;
			}
			if (h != null) {
				f.owed = Math.max(0, f.owed + cruciblesHeld(h) - heldAtOpen);
			}
			closeScreen(c);
			say("The furnace at " + f.pos().toShortString() + " kept refusing what I gave it. Skipping it for a minute.", Formatting.YELLOW);
			f.readyAt = now() + 60000;
			f.blockedUntil = now() + 60000;
			done(10);
			return;
		}
		switch (stage) {
			case 0 -> {
				if (openHandler(c) != null) {
					closeScreen(c);
					wait = 3;
					return;
				}
				Vec3d center = Vec3d.ofCenter(f.pos());
				if (!walkTo(c, center, config.reach)) {
					if (timer > 400) {
						f.readyAt = now() + 30000;
						say("Couldn't reach the furnace at " + f.pos().toShortString(), Formatting.YELLOW);
						done(10);
					}
					return;
				}
				if (!turn(c.player, center, 18f)) {
					return;
				}
				openBlock(c, f.pos());
				dbg("opening the furnace at " + f.pos().toShortString());
				stage = 1;
				timer = 0;
			}
			case 1 -> {
				if (openHandler(c) != null) {
					dbg("furnace open: " + furnaceSummary(openHandler(c)));
					stage = 2;
					metalFirst = false;
					metalTaken = false;
					visitStart = now();
					topUpClicks = 0;
					takeClicks = 0;
					fillClicks = 0;
					fillPressed = false;
					filling.clear();
					passes = 0;
					heldAtOpen = cruciblesHeld(openHandler(c));
					refused.clear();
					wait = human(4, 8);
					return;
				}
				if (timer > 40) {
					dbg("the furnace at " + f.pos().toShortString() + " didn't open");
					if (++f.fails >= 3) {
						f.readyAt = now() + 60000;
						f.blockedUntil = now() + 60000;
						f.fails = 0;
					}
					done(10);
				}
			}
			case 2 -> {
				// 1. take out any crucible tongs that have filled up (metal first, so none goes to waste)
				ScreenHandler h = openHandler(c);
				if (h == null) {
					dbg("the furnace menu closed");
					f.readyAt = now() + config.waitSeconds * 1000L;
					done(5);
					return;
				}
				if (!h.getCursorStack().isEmpty()) {
					if (!stow(c, h, true)) {
						closeScreen(c);
						fail("No room in your inventory.");
						return;
					}
					wait = menuWait();
					return;
				}
				int size = h.slots.size() - 36;
				if (takeClicks < 9) {
					for (int i = 0; i < size; i++) {
						ItemStack st = h.getSlot(i).getStack();
						if (inFurnaceCrucible(h, i) && count(st) > 0 && !refused.contains(i)) {
							dbg("taking " + name(st) + " from slot " + i);
							learnTongs(st, true);
							takeClicks++;
							refused.add(i); // one go per slot per pass
							if (!config.metalSlots.contains(i)) {
								config.metalSlots.add(i);
								save();
							}
							click(c, h, i, 0, SlotActionType.PICKUP);
							wait = menuWait();
							return;
						}
					}
				}
				refused.clear();
				stage = 3;
			}
			case 3 -> {
				// 2. put empty "Tongs (Crucible)" into the free crucible slots under the bars
				ScreenHandler h = openHandler(c);
				if (h == null) {
					dbg("the furnace menu closed");
					f.readyAt = now() + config.waitSeconds * 1000L;
					done(5);
					return;
				}
				int size = h.slots.size() - 36;
				ItemStack cur = h.getCursorStack();
				if (!cur.isEmpty() && !(isCrucible(cur) && count(cur) == 0)) {
					stow(c, h, true);
					wait = menuWait();
					return;
				}
				List<Integer> slots = crucibleSlots(h);
				int free = -1;
				for (int i : slots) {
					if (free < 0 && h.getSlot(i).getStack().isEmpty() && !refused.contains(i)) {
						free = i;
					}
				}
				// empties owed to other furnaces go back to those, not in here
				int empties = emptyCrucibles(h) - owedElsewhere(f);
				if (free < 0 || fillClicks >= 6 || (cur.isEmpty() && empties <= 0)) {
					if (!cur.isEmpty()) {
						stow(c, h, true);
						wait = menuWait();
						return;
					}
					if (fillClicks == 0 && passes == 0) {
						dbg("crucible slots " + slots + (free < 0 ? " (none free)" : "") + ", empty crucible tongs to put in: " + Math.max(0, empties));
					}
					stage = 5;
					return;
				}
				if (cur.isEmpty()) {
					int from = -1;
					for (int i = size; i < size + 36 && from < 0; i++) {
						ItemStack st = h.getSlot(i).getStack();
						if (isCrucible(st) && count(st) == 0) {
							from = i;
						}
					}
					if (from < 0) {
						stage = 5;
						return;
					}
					click(c, h, from, 0, SlotActionType.PICKUP);
					wait = menuWait();
					return;
				}
				dbg("putting empty crucible tongs in slot " + free);
				fillClicks++;
				refused.add(free); // if the server refuses it, don't keep trying this slot
				click(c, h, free, 0, SlotActionType.PICKUP);
				wait = menuWait();
			}
			case 4 -> {
				// 4. click "Fill Crucible Tongs" (bottom right) if there are crucible tongs waiting in the slots, then close
				ScreenHandler h = openHandler(c);
				if (h == null) {
					dbg("the furnace menu closed");
					f.readyAt = now() + config.waitSeconds * 1000L;
					done(5);
					return;
				}
				if (!h.getCursorStack().isEmpty()) {
					stow(c, h, true);
					wait = menuWait();
					return;
				}
				boolean waiting = false;
				for (int i : crucibleSlots(h)) {
					ItemStack st = h.getSlot(i).getStack();
					waiting |= isCrucible(st) && count(st) < 3;
				}
				int button = fillButton(h);
				if (waiting && !fillPressed && button >= 0) {
					dbg("clicking Fill Crucible Tongs (slot " + button + ")");
					fillPressed = true;
					click(c, h, button, 0, SlotActionType.PICKUP);
					stage = 2; // take any that filled straight away (then top up again and close)
					passes++;
					wait = menuWait() + human(10, 14);
					return;
				}
				if (waiting && button < 0 && !fillPressed) {
					dbg("no Fill Crucible Tongs button found: " + furnaceSummary(h));
				}
				fillPressed = true;
				finishVisit(c, f, h);
			}
			case 5 -> {
				// 3. top up raw iron and coal (coal goes right below the raw iron)
				ScreenHandler h = openHandler(c);
				if (h == null) {
					dbg("the furnace menu closed");
					f.readyAt = now() + config.waitSeconds * 1000L;
					done(5);
					return;
				}
				int coal = coalSlot(h);
				if (topUpClicks < 20 && (topUp(c, h, config.oreSlot, config.oreItem) || topUp(c, h, coal, config.fuelItem))) {
					topUpClicks++; // a full furnace refuses more, so don't keep trying forever
					dbg("top-up click " + topUpClicks + " (raw iron slot " + config.oreSlot + ", coal slot " + coal + " has " + (coal < 0 ? "?" : name(h.getSlot(coal).getStack()) + " x" + h.getSlot(coal).getStack().getCount()) + "), cursor now " + name(h.getCursorStack()) + " x" + h.getCursorStack().getCount());
					wait = menuWait();
					return;
				}
				if (!h.getCursorStack().isEmpty()) {
					stow(c, h, false);
					wait = menuWait();
					return;
				}
				if (!fillPressed) {
					stage = 4; // click Fill Crucible Tongs last, once the furnace has raw iron and coal
					return;
				}
				finishVisit(c, f, h);
			}
		}
	}

	private static void finishVisit(MinecraftClient c, Furnace f, ScreenHandler h) {
		if (f.needsStock) {
			f.needsStock = false;
			dbg("stocked the furnace at " + f.pos().toShortString());
		}
		ItemStack ore = config.oreSlot >= 0 && config.oreSlot < h.slots.size() - 36 ? h.getSlot(config.oreSlot).getStack() : ItemStack.EMPTY;
		int cs = coalSlot(h);
		ItemStack coal = cs >= 0 && cs < h.slots.size() - 36 ? h.getSlot(cs).getStack() : ItemStack.EMPTY;
		List<Double> bottoms = bottomBars(h);
		double bars = 0;
		for (double v : bottoms) {
			bars = Math.max(bars, v);
		}
		f.out = (ore.isEmpty() || coal.isEmpty()) && bars < 1;
		int outs = 0;
		for (Furnace o : config.furnaces) {
			outs += o.out ? 1 : 0;
		}
		dbg("furnace " + f.pos().toShortString() + ": raw iron " + ore.getCount() + ", coal " + coal.getCount() + ", bottom of the bars " + bottoms
				+ (f.out ? " - used up" : "") + " (" + outs + " of " + config.furnaces.size() + " used up)");
		if (outs >= config.furnaces.size()) {
			say("Every furnace has used up its raw iron and coal: restocking them all.", Formatting.YELLOW);
			for (Furnace o : config.furnaces) {
				o.out = false;
				o.needsStock = true;
			}
		}
		int heldNow = cruciblesHeld(h);
		f.owed = Math.max(0, f.owed + heldNow - heldAtOpen);
		if (f.owed > 0 && heldNow == heldAtOpen && fillClicks == 0) {
			f.owed = 0; // came to put tongs back but there was no free slot: stop coming back for them
		}
		dbg("furnace done (took " + takeClicks + ", put in " + fillClicks + ", top-up clicks " + topUpClicks + ", owes back " + f.owed + "), back in " + config.waitSeconds + "s");
		closeScreen(c);
		f.readyAt = now() + config.waitSeconds * 1000L;
		done(human(4, 8));
	}

	/** Crucible tongs (empty or filled) in the player part of an open menu, plus the cursor. */
	static int cruciblesHeld(ScreenHandler h) {
		int size = h.slots.size() - 36, n = isCrucible(h.getCursorStack()) ? 1 : 0;
		for (int i = size; i < size + 36; i++) {
			n += isCrucible(h.getSlot(i).getStack()) ? 1 : 0;
		}
		return n;
	}

	static int emptyCrucibles(ScreenHandler h) {
		int size = h.slots.size() - 36, n = 0;
		for (int i = size; i < size + 36; i++) {
			ItemStack st = h.getSlot(i).getStack();
			n += isCrucible(st) && count(st) == 0 ? 1 : 0;
		}
		return n;
	}

	static int owedElsewhere(Furnace f) {
		int n = 0;
		for (Furnace o : config.furnaces) {
			n += o == f ? 0 : o.owed;
		}
		return n;
	}

	/** A furnace that crucible tongs were taken from, to put the empty ones back into. */
	static Furnace owedFurnace(MinecraftClient c, PlayerInventory inv) {
		if (findInv(inv, s -> isCrucible(s) && count(s) == 0) < 0) {
			return null;
		}
		Furnace best = null;
		double bd = 1e18;
		Vec3d me = c.player.getEyePos();
		for (Furnace f : config.furnaces) {
			if (f.owed > 0 && now() >= f.blockedUntil) {
				double d = Vec3d.ofCenter(f.pos()).squaredDistanceTo(me);
				if (d < bd) {
					bd = d;
					best = f;
				}
			}
		}
		return best;
	}

	private static void tickPour(MinecraftClient c) {
		Mold m = curMold;
		PlayerInventory inv = c.player.getInventory();
		switch (stage) {
			case 0 -> {
				closeScreen(c);
				int i = findInv(inv, Blacksmith::isFilledCrucible);
				if (i < 0) {
					done(5);
					return;
				}
				heldSlot = hold(c, i);
				stage = 1;
				wait = 2;
			}
			case 1 -> {
				Vec3d aim = moldAim(c, m);
				if (!walkTo(c, aim, config.reach)) {
					if (timer > 400) {
						dbg("couldn't reach the mold at " + xyz(m.pos()) + ", skipping it for 5 minutes");
						m.state = 2;
						m.filledAt = now() + 300000;
						done(5);
					}
					return;
				}
				if (!turn(c.player, aim, 20f)) {
					return;
				}
				ItemStack held = inv.getStack(heldSlot);
				if (!isFilledCrucible(held)) {
					stage = 0;
					return;
				}
				heldName = name(held);
				heldCount = count(held);
				String metal = metal(held);
				if (!useMold(c, m)) {
					dbg("no mold at " + xyz(m.pos()) + ", skipping it");
					m.state = 2; // the mold isn't there: skip it
					m.filledAt = now() + 600000;
					done(5);
					return;
				}
				m.metal = moldMetal(metal);
				stage = 2;
				wait = human(5, 8);
			}
			case 2 -> {
				ItemStack held = inv.getStack(heldSlot);
				boolean poured = held.isEmpty() || !name(held).equals(heldName) || count(held) < heldCount;
				dbg(poured ? "poured: " + heldName + " -> " + name(held) : "the mold didn't take any (" + heldName + "): it's already full");
				m.state = 1;
				m.filledAt = poured ? now() : now() - config.coolSeconds * 1000L; // didn't take any: it was already full
				m.fails = 0;
				m.tried.clear();
				if (!poured) {
					m.metal = null; // full of something poured before: find out what when picking it up
				}
				save();
				done(human(2, 5));
			}
		}
	}

	private static void tickCollect(MinecraftClient c) {
		Mold m = curMold;
		PlayerInventory inv = c.player.getInventory();
		switch (stage) {
			case 0 -> {
				closeScreen(c);
				final String metal = m.metal;
				if (m.tried == null) {
					m.tried = new java.util.HashSet<>();
				}
				int i = -1;
				if (metal != null) {
					// known metal: tongs already holding that metal, else empty tongs
					i = findInv(inv, s -> isTongs(s) && count(s) > 0 && metal.equals(moldMetal(metal(s))) && count(s) < config.target);
					if (i < 0) {
						i = findInv(inv, s -> isTongs(s) && count(s) == 0);
					}
				} else {
					// not sure what's in it: empty tongs take anything, else try each metal's tongs once
					if (!m.tried.contains("empty")) {
						i = findInv(inv, s -> isTongs(s) && count(s) == 0);
					}
					if (i < 0) {
						i = findInv(inv, s -> isTongs(s) && count(s) > 0 && count(s) < config.target && !m.tried.contains(moldMetal(metal(s))));
					}
					if (i < 0 && !m.tried.isEmpty() && (m.tried.contains("empty") || m.tried.size() >= 2)) {
						dbg("nothing to pick up at " + xyz(m.pos()) + " with any tongs: it's empty");
						m.state = 0;
						m.tried.clear();
						save();
						done(2);
						return;
					}
				}
				if (i < 0) {
					if (config.chest != null) {
						dbg("no tongs for " + (metal == null ? "the metal" : metal) + " at " + xyz(m.pos()) + ": getting empty ones from the chest");
						start(Task.DEPOSIT, "Getting empty tongs from the chest");
						return;
					}
					fail("No tongs to pick up " + (metal == null ? "the metal" : metal) + " with.");
					return;
				}
				heldSlot = hold(c, i);
				stage = 1;
				wait = 2;
			}
			case 1 -> {
				Vec3d aim = moldAim(c, m);
				if (!walkTo(c, aim, config.reach)) {
					if (timer > 400) {
						m.filledAt = now();
						done(5);
					}
					return;
				}
				if (!turn(c.player, aim, 20f)) {
					return;
				}
				ItemStack held = inv.getStack(heldSlot);
				if (!isTongs(held)) {
					stage = 0;
					return;
				}
				heldName = name(held);
				heldCount = count(held);
				useMold(c, m);
				stage = 2;
				wait = human(5, 8);
			}
			case 2 -> {
				ItemStack held = inv.getStack(heldSlot);
				boolean got = count(held) > heldCount || !name(held).equals(heldName);
				dbg("pick up at " + xyz(m.pos()) + ": " + heldName + " -> " + name(held) + (got ? "" : " (nothing)"));
				if (got) {
					learnTongs(held, false);
					m.state = 0;
					m.metal = null;
					m.fails = 0;
					m.tried.clear();
				} else if (heldCount == 0) {
					dbg("empty tongs got nothing at " + xyz(m.pos()) + ": it's empty");
					m.state = 0; // empty tongs pick up any metal, so there's nothing there
					m.metal = null;
					m.tried.clear();
				} else if (m.metal == null) {
					m.tried.add(heldCount == 0 ? "empty" : moldMetal(metal(held))); // next time try other tongs
					m.filledAt = Math.min(m.filledAt, now() - config.coolSeconds * 1000L);
				} else if (++m.fails >= 2) {
					dbg("the right tongs got nothing twice at " + xyz(m.pos()) + ": not sure what's in it now");
					m.metal = null; // maybe it's the other metal: find out with other tongs
					m.fails = 0;
					m.tried.add(heldCount == 0 ? "empty" : moldMetal(metal(held)));
				} else {
					m.filledAt = now() - config.coolSeconds * 1000L + 3000; // still hot? try again in 3 s
				}
				save();
				done(human(2, 5));
			}
		}
	}

	private static void tickDeposit(MinecraftClient c) {
		BlockPos chest = new BlockPos(config.chest[0], config.chest[1], config.chest[2]);
		switch (stage) {
			case 0 -> {
				if (openHandler(c) != null) {
					closeScreen(c);
					wait = 3;
					return;
				}
				Vec3d center = Vec3d.ofCenter(chest);
				if (!walkTo(c, center, config.reach)) {
					if (timer > 400) {
						fail("Couldn't reach the chest at " + chest.toShortString());
					}
					return;
				}
				if (!turn(c.player, center, 18f)) {
					return;
				}
				openBlock(c, chest);
				stage = 1;
				timer = 0;
			}
			case 1 -> {
				if (openHandler(c) != null) {
					stage = 2;
					wait = human(4, 8);
				} else if (timer > 40) {
					fail("The chest didn't open.");
				}
			}
			case 2 -> {
				ScreenHandler h = openHandler(c);
				if (h == null) {
					done(5);
					return;
				}
				int size = h.slots.size() - 36;
				for (int s = size; s < size + 36; s++) {
					ItemStack st = h.getSlot(s).getStack();
					if (isTongs(st) && count(st) >= config.target) {
						click(c, h, s, 0, SlotActionType.QUICK_MOVE);
						wait = human(3, 6);
						return;
					}
				}
				stage = 3;
			}
			case 3 -> {
				ScreenHandler h = openHandler(c);
				if (h == null) {
					done(5);
					return;
				}
				int size = h.slots.size() - 36;
				boolean haveEmpty = false;
				for (int s = size; s < size + 36; s++) {
					ItemStack st = h.getSlot(s).getStack();
					if (isTongs(st) && count(st) == 0) {
						haveEmpty = true;
					}
				}
				if (!haveEmpty) {
					for (int s = 0; s < size; s++) {
						ItemStack st = h.getSlot(s).getStack();
						if (isTongs(st) && count(st) == 0) {
							click(c, h, s, 0, SlotActionType.QUICK_MOVE);
							wait = human(3, 6);
							stage = 4;
							return;
						}
					}
					say("No empty tongs left in the chest.", Formatting.YELLOW);
				}
				stage = 4;
			}
			case 4 -> {
				closeScreen(c);
				PlayerInventory inv = c.player.getInventory();
				if (findInv(inv, s -> isTongs(s) && count(s) < config.target) < 0) {
					fail("Out of empty tongs: put more in the chest.");
					return;
				}
				done(human(4, 8));
			}
		}
	}

	/** Crafts blocks back into items in the 2x2 grid of your inventory (no screen needed). */
	private static void tickCraft(MinecraftClient c) {
		ScreenHandler h = c.player.playerScreenHandler;
		switch (stage) {
			case 0 -> {
				closeScreen(c);
				if (!h.getCursorStack().isEmpty()) {
					stage = 9;
					return;
				}
				int from = -1;
				for (int s = 9; s <= 44; s++) {
					if (isItem(h.getSlot(s).getStack(), craftWhat)) {
						from = s;
						break;
					}
				}
				if (from < 0) {
					done(5);
					return;
				}
				click(c, h, from, 0, SlotActionType.PICKUP);
				heldSlot = from;
				stage = 1;
				wait = human(2, 4);
			}
			case 1 -> {
				// drop blocks one at a time into the first grid slot
				if (craftLeft > 0 && !h.getCursorStack().isEmpty()) {
					click(c, h, 1, 1, SlotActionType.PICKUP);
					craftLeft--;
					wait = human(1, 3);
					return;
				}
				stage = 2;
			}
			case 2 -> {
				if (!h.getCursorStack().isEmpty()) {
					click(c, h, heldSlot, 0, SlotActionType.PICKUP); // rest back where it came from
					wait = human(2, 4);
					return;
				}
				stage = 3;
				wait = human(3, 5);
			}
			case 3 -> {
				if (!h.getSlot(0).getStack().isEmpty()) {
					click(c, h, 0, 0, SlotActionType.QUICK_MOVE); // craft them all
				}
				stage = 4;
				wait = human(4, 6);
			}
			case 4 -> {
				if (!h.getSlot(1).getStack().isEmpty()) {
					click(c, h, 1, 0, SlotActionType.QUICK_MOVE); // anything left back to the inventory
				}
				done(human(3, 6));
			}
			case 9 -> {
				// something was on the cursor: put it down first
				for (int s = 9; s <= 44; s++) {
					if (h.getSlot(s).getStack().isEmpty()) {
						click(c, h, s, 0, SlotActionType.PICKUP);
						break;
					}
				}
				stage = 0;
				wait = 3;
			}
		}
	}

	// ===================================================================== commands

	private static int status(FabricClientCommandSource src) {
		src.sendFeedback(Text.literal("Blacksmith: " + (running ? "running (" + status + ")" : "stopped") + (learning ? ", LEARNING" : "")).formatted(Formatting.GOLD));
		src.sendFeedback(Text.literal(String.format(Locale.ROOT, "  %d furnaces, %d molds, chest %s",
				config.furnaces.size(), config.molds.size(), config.chest == null ? "not set" : config.chest[0] + " " + config.chest[1] + " " + config.chest[2])).formatted(Formatting.WHITE));
		src.sendFeedback(Text.literal(String.format(Locale.ROOT, "  furnace slots: raw iron %s, coal %s; crucible tongs are %s",
				config.oreSlot < 0 ? "?" : config.oreSlot, config.fuelSlot < 0 ? "?" : config.fuelSlot,
				config.crucibleId == null ? "minecraft:iron_hoe (default)" : config.crucibleId)).formatted(Formatting.WHITE));
		src.sendFeedback(Text.literal(String.format(Locale.ROOT, "  wait %ds, cool %ds, tongs full at x%d, menu click delay %d ticks", config.waitSeconds, config.coolSeconds, config.target, config.clickDelay)).formatted(Formatting.WHITE));
		src.sendFeedback(Text.literal("  /smith learn | learn stop | start | stop | set chest | add furnace | add mold | molds scan | clear molds | clear furnaces | wait <s> | cool <s> | target <n> | delay <ticks> | debug").formatted(Formatting.DARK_GRAY));
		return 1;
	}

	private static int startBot(FabricClientCommandSource src) {
		if (config.furnaces.isEmpty() || config.molds.isEmpty()) {
			src.sendError(Text.literal("Not learned yet. Run /smith learn and do one round by hand: fill a furnace with raw iron and coal, "
					+ "take the filled crucible tongs out, pour into the molds, pick them up with tongs and put full tongs in the chest."));
			return 0;
		}
		learning = false;
		running = true;
		task = Task.NONE;
		wait = 0;
		for (Furnace f : config.furnaces) {
			f.readyAt = 0;
			f.fails = 0;
		}
		collecting = false;
		round.clear();
		for (Furnace f : config.furnaces) {
			f.needsStock = true;
			f.out = false;
		}
		if (config.furnaces.size() < 2) {
			say("Only " + config.furnaces.size() + " furnace is set. Look at one and /smith furnaces scan to add the whole row.", Formatting.YELLOW);
		}
		for (Mold m : config.molds) {
			m.fails = 0;
			if (m.tried == null) {
				m.tried = new java.util.HashSet<>();
			}
			m.tried.clear();
			if (m.state == 2) {
				m.state = 0;
			}
		}
		int full = 0;
		for (Mold m : config.molds) {
			full += m.state == 1 ? 1 : 0;
		}
		if (full > 0) {
			say(full + " molds are remembered as filled (/smith molds reset if they're empty now).", Formatting.GRAY);
		}
		src.sendFeedback(Text.literal("Blacksmith bot started. /smith stop (or the toggle key) to stop.").formatted(Formatting.GREEN));
		return 1;
	}

	private static BlockPos lookedBlock(MinecraftClient c) {
		HitResult h = c.crosshairTarget;
		return h instanceof BlockHitResult b && h.getType() == HitResult.Type.BLOCK ? b.getBlockPos() : null;
	}

	@Override
	public void onInitializeClient() {
		configFile = FabricLoader.getInstance().getConfigDir().resolve("blacksmith.json");
		load();
		Anvil.init();
		SmithTable.init();
		KeyBinding.Category cat = KeyBinding.Category.create(Identifier.of("blacksmith", "main"));
		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.blacksmith.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN, cat));

		ClientTickEvents.END_CLIENT_TICK.register(c -> {
			tickCount++;
			while (toggleKey.wasPressed()) {
				if (running) {
					stop();
					say("Stopped.", Formatting.YELLOW);
				} else if (c.player != null) {
					running = true;
					task = Task.NONE;
					say("Started.", Formatting.GREEN);
				}
			}
			if (c.player == null) {
				if (running) {
					stop();
				}
				return;
			}
			if (learning) {
				learnTick(c);
			}
			if (running) {
				tickBot(c);
			}
		});

		UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
			if (world.isClient() && hand == Hand.MAIN_HAND) {
				lastBlock = hit.getBlockPos();
				if (learning && tongsLike(player.getMainHandStack()) && !isFurnace(lastBlock)) {
					Use u = new Use();
					u.held = player.getMainHandStack().copy();
					u.heldSlot = player.getInventory().getSelectedSlot();
					u.pos = Vec3d.ofCenter(lastBlock);
					u.entity = false;
					u.dueTick = tickCount + 6;
					pendingUses.add(u);
				}
			}
			return ActionResult.PASS;
		});
		UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
			if (world.isClient() && hand == Hand.MAIN_HAND && learning && tongsLike(player.getMainHandStack())) {
				Vec3d p = entity.getBoundingBox().getCenter();
				for (Use u : pendingUses) {
					if (u.pos.squaredDistanceTo(p) < 0.01) {
						return ActionResult.PASS; // the same click reported twice
					}
				}
				Use u = new Use();
				u.held = player.getMainHandStack().copy();
				u.heldSlot = player.getInventory().getSelectedSlot();
				u.pos = p;
				u.entity = true;
				u.type = Registries.ENTITY_TYPE.getId(entity.getType()).toString();
				u.dueTick = tickCount + 6;
				pendingUses.add(u);
			}
			return ActionResult.PASS;
		});

		ClientCommandRegistrationCallback.EVENT.register((d, access) -> d.register(literal("smith")
				.executes(ctx -> status(ctx.getSource()))
				.then(literal("status").executes(ctx -> status(ctx.getSource())))
				.then(literal("start").executes(ctx -> startBot(ctx.getSource())))
				.then(literal("stop").executes(ctx -> {
					stop();
					ctx.getSource().sendFeedback(Text.literal("Blacksmith bot stopped.").formatted(Formatting.YELLOW));
					return 1;
				}))
				.then(literal("learn")
						.executes(ctx -> {
							stop();
							learning = true;
							ctx.getSource().sendFeedback(Text.literal("Learning. Do one round by hand: open each crucible furnace and put raw iron and coal in, "
									+ "take the filled crucible tongs out, right-click the molds with them, pick the metal up with tongs, "
									+ "and put a full pair of tongs in the chest. Each thing it learns shows in chat. /smith learn stop when done.").formatted(Formatting.AQUA));
							return 1;
						})
						.then(literal("stop").executes(ctx -> {
							learning = false;
							save();
							return status(ctx.getSource());
						})))
				.then(literal("set").then(literal("chest").executes(ctx -> {
					BlockPos b = lookedBlock(MinecraftClient.getInstance());
					if (b == null) {
						ctx.getSource().sendError(Text.literal("Look at the chest."));
						return 0;
					}
					config.chest = new int[]{b.getX(), b.getY(), b.getZ()};
					save();
					ctx.getSource().sendFeedback(Text.literal("Chest set at " + b.toShortString()).formatted(Formatting.GREEN));
					return 1;
				})))
				.then(literal("add")
						.then(literal("furnace").executes(ctx -> {
							BlockPos b = lookedBlock(MinecraftClient.getInstance());
							if (b == null) {
								ctx.getSource().sendError(Text.literal("Look at the crucible furnace."));
								return 0;
							}
							lastBlock = b;
							furnaceSeen(config.furnaceTitle);
							return 1;
						}))
						.then(literal("mold").executes(ctx -> {
							MinecraftClient c = MinecraftClient.getInstance();
							Mold m = new Mold();
							if (c.crosshairTarget instanceof EntityHitResult eh) {
								Vec3d p = eh.getEntity().getBoundingBox().getCenter();
								m.x = p.x;
								m.y = p.y;
								m.z = p.z;
								m.entity = true;
								m.type = Registries.ENTITY_TYPE.getId(eh.getEntity().getType()).toString();
							} else {
								BlockPos b = lookedBlock(c);
								if (b == null) {
									ctx.getSource().sendError(Text.literal("Look at a mold."));
									return 0;
								}
								Vec3d p = Vec3d.ofCenter(b);
								m.x = p.x;
								m.y = p.y;
								m.z = p.z;
							}
							config.molds.add(m);
							save();
							ctx.getSource().sendFeedback(Text.literal("Mold " + config.molds.size() + " added").formatted(Formatting.GREEN));
							return 1;
						})))
				.then(literal("furnaces").then(literal("scan").executes(ctx -> {
					// every block like the one you're looking at, at the same height, within 24 blocks
					MinecraftClient c = MinecraftClient.getInstance();
					BlockPos ref = lookedBlock(c);
					if (ref == null) {
						ctx.getSource().sendError(Text.literal("Look at one crucible furnace."));
						return 0;
					}
					int added = 0;
					for (BlockPos b : sameBlocks(c, ref)) {
						boolean known = false;
						for (Furnace f : config.furnaces) {
							known |= f.pos().equals(b);
						}
						if (!known) {
							Furnace f = new Furnace();
							f.x = b.getX();
							f.y = b.getY();
							f.z = b.getZ();
							config.furnaces.add(f);
							added++;
						}
					}
					save();
					ctx.getSource().sendFeedback(Text.literal("Added " + added + " furnaces (" + config.furnaces.size() + " total, "
							+ Registries.BLOCK.getId(c.world.getBlockState(ref).getBlock()) + ")").formatted(Formatting.GREEN));
					return 1;
				})))
				.then(literal("molds").then(literal("reset").executes(ctx -> {
					for (Mold m : config.molds) {
						m.state = 0;
						m.metal = null;
						m.fails = 0;
					}
					collecting = false;
					save();
					ctx.getSource().sendFeedback(Text.literal("All " + config.molds.size() + " molds marked empty.").formatted(Formatting.YELLOW));
					return 1;
				})).then(literal("scan").executes(ctx -> {
					// every entity (or block) of the same kind as the one you're looking at, at the same height, within 24 blocks
					MinecraftClient c = MinecraftClient.getInstance();
					if (!(c.crosshairTarget instanceof EntityHitResult eh)) {
						BlockPos ref = lookedBlock(c);
						if (ref == null) {
							ctx.getSource().sendError(Text.literal("Look at one mold."));
							return 0;
						}
						int added = 0;
						for (BlockPos b : sameBlocks(c, ref)) {
							Vec3d p = Vec3d.ofCenter(b);
							boolean known = false;
							for (Mold m : config.molds) {
								known |= m.pos().squaredDistanceTo(p) < 0.25;
							}
							if (!known) {
								Mold m = new Mold();
								m.x = p.x;
								m.y = p.y;
								m.z = p.z;
								config.molds.add(m);
								added++;
							}
						}
						save();
						ctx.getSource().sendFeedback(Text.literal("Added " + added + " molds (" + config.molds.size() + " total, blocks)").formatted(Formatting.GREEN));
						return 1;
					}
					Entity ref = eh.getEntity();
					String type = Registries.ENTITY_TYPE.getId(ref.getType()).toString();
					double y = ref.getBoundingBox().getCenter().y;
					int added = 0;
					for (Entity e : c.world.getOtherEntities(c.player, ref.getBoundingBox().expand(24, 2, 24))) {
						if (!Registries.ENTITY_TYPE.getId(e.getType()).toString().equals(type)) {
							continue;
						}
						Vec3d p = e.getBoundingBox().getCenter();
						if (Math.abs(p.y - y) > 0.6) {
							continue;
						}
						boolean known = false;
						for (Mold m : config.molds) {
							if (m.pos().squaredDistanceTo(p) < 0.25) {
								known = true;
							}
						}
						if (known) {
							continue;
						}
						Mold m = new Mold();
						m.x = p.x;
						m.y = p.y;
						m.z = p.z;
						m.entity = true;
						m.type = type;
						config.molds.add(m);
						added++;
					}
					save();
					ctx.getSource().sendFeedback(Text.literal("Added " + added + " molds (" + config.molds.size() + " total, type " + type + ")").formatted(Formatting.GREEN));
					return 1;
				})))
				.then(literal("clear")
						.then(literal("molds").executes(ctx -> {
							config.molds.clear();
							save();
							ctx.getSource().sendFeedback(Text.literal("Molds cleared").formatted(Formatting.YELLOW));
							return 1;
						}))
						.then(literal("furnaces").executes(ctx -> {
							config.furnaces.clear();
							save();
							ctx.getSource().sendFeedback(Text.literal("Furnaces cleared").formatted(Formatting.YELLOW));
							return 1;
						}))
						.then(literal("all").executes(ctx -> {
							config = new Config();
							save();
							ctx.getSource().sendFeedback(Text.literal("Everything forgotten").formatted(Formatting.YELLOW));
							return 1;
						})))
				.then(literal("wait").then(argument("seconds", IntegerArgumentType.integer(1, 600)).executes(ctx -> {
					config.waitSeconds = IntegerArgumentType.getInteger(ctx, "seconds");
					save();
					return status(ctx.getSource());
				})))
				.then(literal("delay").then(argument("ticks", IntegerArgumentType.integer(2, 100)).executes(ctx -> {
					config.clickDelay = IntegerArgumentType.getInteger(ctx, "ticks");
					save();
					say("Furnace menu clicks are now " + config.clickDelay + " ticks apart (20 = 1 second).", Formatting.YELLOW);
					return 1;
				})))
				.then(literal("cool").then(argument("seconds", IntegerArgumentType.integer(0, 600)).executes(ctx -> {
					config.coolSeconds = IntegerArgumentType.getInteger(ctx, "seconds");
					save();
					return status(ctx.getSource());
				})))
				.then(literal("debug").executes(ctx -> {
					debug = !debug;
					say("Debug messages " + (debug ? "on" : "off") + ".", Formatting.YELLOW);
					return 1;
				}))
				.then(literal("metalfirst").then(argument("above", IntegerArgumentType.integer(0, 1000)).executes(ctx -> {
					config.metalFirstAbove = IntegerArgumentType.getInteger(ctx, "above");
					save();
					return status(ctx.getSource());
				})))
				.then(literal("target").then(argument("n", IntegerArgumentType.integer(1, 10000)).executes(ctx -> {
					config.target = IntegerArgumentType.getInteger(ctx, "n");
					save();
					return status(ctx.getSource());
				})))
		));
	}

	private static void load() {
		try {
			if (Files.exists(configFile)) {
				Config c = GSON.fromJson(Files.readString(configFile), Config.class);
				if (c != null) {
					config = c;
					if (config.furnaces == null) {
						config.furnaces = new ArrayList<>();
					}
					if (config.molds == null) {
						config.molds = new ArrayList<>();
					}
					if (config.metalSlots == null) {
						config.metalSlots = new ArrayList<>();
					}
				}
			}
		} catch (Exception e) {
			org.slf4j.LoggerFactory.getLogger("blacksmith").warn("Couldn't read {}", configFile, e);
		}
	}

	static void save() {
		try {
			Files.writeString(configFile, GSON.toJson(config));
		} catch (Exception e) {
			org.slf4j.LoggerFactory.getLogger("blacksmith").warn("Couldn't write {}", configFile, e);
		}
	}
}
