package dev.keytimer;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.state.property.Properties;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;

/**
 * "harvest" step: farms a whole wheat field on its own, forever (or once).
 *
 * <ul>
 * <li>Waits until {@code ripePct}% of the field's farmland has fully grown wheat, then harvests every ripe crop.</li>
 * <li>Gets a scythe from the chests on the north side first (tries the next chest if one is empty) and holds it.
 *     It watches which neighbours break with each swing and learns which way the scythe's 3x1 cut goes.</li>
 * <li>Works the field in 3-wide lanes (the scythe's width) so you walk over the drops and pick them up.</li>
 * <li>Replants after every {@code replantPct}% of the field (sooner if the inventory can't carry that many seeds).</li>
 * <li>When the inventory is full, walks to the water stream on the south side and throws in the wheat and any seeds
 *     not needed for replanting.</li>
 * <li>Human-like: turns smoothly, varies its click timing, pauses now and then, walks while it cuts, and slows down by
 *     itself if the server starts rejecting breaks.</li>
 * </ul>
 */
final class Harvest {
	private Harvest() {
	}

	private static final Random RNG = new Random();

	static boolean active;
	/** Stop after one full harvest (and replant) and carry on with the next step. */
	private static boolean once;
	private static int ripePct = 90, replantPct = 25;
	private static String toolName = "scythe";

	// ------------------------------------------------------------- the field
	private static boolean haveField;
	private static int fx0, fx1, fz0, fz1, fy; // fy = the wheat layer (where you stand); farmland is fy - 1
	/** Lanes run along X when the field is wider than deep. a = along the lane, b = across. */
	private static boolean alongX;
	private static int laneCount;
	/** Survives rejoins: a harvest that was started keeps going even though under 90% is ripe now. */
	private static boolean season;
	private static boolean justFinished;
	private static String seasonField = "";

	// ------------------------------------------------------------- scan results
	private static int total, ripe, empty, growing, unloaded;
	private static int[] laneRipe = new int[0], laneEmpty = new int[0], laneUnloaded = new int[0];
	private static int[] laneRipeMin = new int[0], laneRipeMax = new int[0], laneEmptyMin = new int[0], laneEmptyMax = new int[0];
	private static long lastScan;

	// ------------------------------------------------------------- phases
	private static final int P_START = 0, P_TOOL = 1, P_WAIT = 2, P_HARVEST = 3, P_REPLANT = 4, P_DUMP = 5, P_DONE = 6;
	private static int phase;
	/** What to go back to after a dump trip. */
	private static int afterDump;
	private static long nextStatusAt;

	// lanes
	private static int lane = -1, laneDir = 1;
	private static double laneEnd;
	private static double laneProgressA;
	private static long laneProgressAt;
	private static boolean laneEntering;
	private static boolean planting; // lane work is planting instead of cutting
	/** Where to pick a lane up again after a dump trip (-1 = none). */
	private static int resumeLane = -1, resumeDir = 1;
	private static double resumeA;

	// targets
	private static BlockPos target;
	private static Vec3d targetAim;
	private static long targetSince;
	/** Crops it couldn't get its crosshair onto in time: left alone for a few seconds. */
	private static final Map<Long, Long> avoidUntil = new HashMap<>();
	private static long nextHitAt, pauseUntil;
	private static int hitsUntilPause;
	private static final Set<Long> skip = new HashSet<>();
	private static final Map<Long, Integer> fails = new HashMap<>();
	private static final ArrayDeque<long[]> pendingChecks = new ArrayDeque<>(); // [pos, checkAtTick, kind 0=cut 1=plant]
	private static long ticks;
	private static int harvestedSinceReplant, cutTotal, plantedTotal, trips;

	// scythe learning: which neighbours break along with the one you hit
	private static int sideBreaks, lineBreaks, learnSamples;
	/** 0 = not sure yet, 1 = the cut goes sideways (left/right of where you face), 2 = along where you face, 3 = single block. */
	private static int sweep;
	private static final ArrayDeque<long[]> sweepChecks = new ArrayDeque<>(); // [pos, facingIndex, checkAtTick, sideMask]

	// adaptive speed: slow down if the server rejects breaks
	private static double rate = 6.0; // hits a second
	private static int recentHits, recentRejects;

	// paths
	private static final List<double[]> path = new ArrayList<>();
	private static int pathIndex;
	private static double pathBest;
	private static long pathBestAt;
	private static int pathFails;
	private static double goalX, goalZ;

	// tool chests
	private static final Set<Long> emptyChests = new HashSet<>();
	private static BlockPos chest;
	private static Vec3d chestAim;
	private static int toolStage, toolTicks, toolTries;
	private static long noToolUntil;
	private static boolean warnedNoTool;

	// dumping
	private static int dumpStage, dumpDelay;
	private static Vec3d dumpAim;
	private static final Set<Long> badDumpSpots = new HashSet<>();

	// ================================================================ lifecycle

	/** Starts (or, after a rejoin, picks up) a harvest step. */
	static void begin(MinecraftClient client, KeyTimer.Step step) {
		once = step.stacks == 1;
		ripePct = step.harvestRipe != null ? step.harvestRipe : 90;
		replantPct = step.harvestReplant != null ? step.harvestReplant : 25;
		toolName = step.item != null && !step.item.isBlank() ? step.item.toLowerCase(java.util.Locale.ROOT) : "scythe";
		haveField = step.mineX1 != null ? fieldFromBox(client, step) : detectField(client);
		if (!haveField) {
			KeyTimer.say(Text.literal("Harvest: couldn't find the field. Stand on (or right next to) the farmland and start again, "
					+ "or give its corners: /keytimer add harvest x1 y z1 x2 y z2 wait").formatted(Formatting.RED));
			active = false;
			return;
		}
		String id = fx0 + "," + fz0 + "," + fx1 + "," + fz1 + "," + fy;
		if (!id.equals(seasonField)) {
			season = false;
			seasonField = id;
		}
		alongX = (fx1 - fx0) >= (fz1 - fz0);
		int across = alongX ? fz1 - fz0 + 1 : fx1 - fx0 + 1;
		laneCount = (across + 2) / 3;
		active = true;
		failed = false;
		phase = P_START;
		lane = -1;
		resumeLane = -1;
		target = null;
		path.clear();
		pendingChecks.clear();
		sweepChecks.clear();
		skip.clear();
		avoidUntil.clear();
		fails.clear();
		badDumpSpots.clear();
		lastScan = 0;
		nextHitAt = 0;
		hitsUntilPause = 20 + RNG.nextInt(30);
		scan(client);
		KeyTimer.say(Text.literal(String.format(java.util.Locale.ROOT,
				"Harvest: field %d x %d (%d farmland, %d%% ripe). Harvests at %d%% ripe, replants every %d%%.",
				fx1 - fx0 + 1, fz1 - fz0 + 1, total, pct(ripe, total), ripePct, replantPct)).formatted(Formatting.GREEN));
	}

	/** Called by /keytimer start: forget a half-done harvest. */
	static void reset() {
		season = false;
		justFinished = false;
		seasonField = "";
		emptyChests.clear();
		noToolUntil = 0;
		warnedNoTool = false;
		cutTotal = 0;
		plantedTotal = 0;
		trips = 0;
		harvestedSinceReplant = 0;
	}

	static void stop(MinecraftClient client) {
		if (!active) {
			return;
		}
		active = false;
		releaseKeys(client);
		if (client.player != null && chestOpen(client)) {
			client.player.closeHandledScreen();
		}
	}

	private static void releaseKeys(MinecraftClient client) {
		KeyTimer.setWalkKeys(client, false, false, false, false);
		client.options.sprintKey.setPressed(false);
		client.options.sneakKey.setPressed(false);
		client.options.jumpKey.setPressed(false);
	}

	/** Something's wrong (no stream, inventory stuck full): Key Timer stops. */
	static boolean failed;

	private static void fail() {
		phase = P_DONE;
		failed = true;
	}

	/** True when the step is over (only with "once"). */
	static boolean finished() {
		return phase == P_DONE;
	}

	// ================================================================ field

	private static boolean fieldFromBox(MinecraftClient client, KeyTimer.Step s) {
		fx0 = Math.min(s.mineX1, s.mineX2);
		fx1 = Math.max(s.mineX1, s.mineX2);
		fz0 = Math.min(s.mineZ1, s.mineZ2);
		fz1 = Math.max(s.mineZ1, s.mineZ2);
		int ylo = Math.min(s.mineY1, s.mineY2) - 1, yhi = Math.max(s.mineY1, s.mineY2) + 1;
		// the farmland layer is whichever Y in the box has the most farmland
		ClientWorld w = client.world;
		int bestY = Integer.MIN_VALUE, best = 0;
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int y = ylo; y <= yhi; y++) {
			int n = 0;
			for (int x = fx0; x <= fx1; x += 2) {
				for (int z = fz0; z <= fz1; z += 2) {
					if (w.getBlockState(m.set(x, y, z)).isOf(Blocks.FARMLAND)) {
						n++;
					}
				}
			}
			if (n > best) {
				best = n;
				bestY = y;
			}
		}
		if (best == 0) {
			return false;
		}
		fy = bestY + 1;
		return true;
	}

	/** Flood-fills the farmland you're standing on (hopping 1-block gaps like paths and water lines). */
	private static boolean detectField(MinecraftClient client) {
		ClientWorld w = client.world;
		ClientPlayerEntity p = client.player;
		BlockPos feet = BlockPos.ofFloored(p.getX(), p.getY() + 0.2, p.getZ());
		BlockPos start = null;
		double bestD = Double.MAX_VALUE;
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int dy = -3; dy <= 1; dy++) {
			for (int dx = -8; dx <= 8; dx++) {
				for (int dz = -8; dz <= 8; dz++) {
					if (w.getBlockState(m.set(feet.getX() + dx, feet.getY() + dy, feet.getZ() + dz)).isOf(Blocks.FARMLAND)) {
						double d = dx * dx + dz * dz + dy * dy * 4;
						if (d < bestD) {
							bestD = d;
							start = m.toImmutable();
						}
					}
				}
			}
		}
		if (start == null) {
			return false;
		}
		int y = start.getY();
		int sx = start.getX(), sz = start.getZ();
		int R = 320;
		Set<Long> seen = new HashSet<>();
		ArrayDeque<int[]> q = new ArrayDeque<>();
		q.add(new int[] {sx, sz});
		seen.add(key(sx, sz));
		int minX = sx, maxX = sx, minZ = sz, maxZ = sz;
		int[][] steps = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {2, 0}, {-2, 0}, {0, 2}, {0, -2}};
		while (!q.isEmpty() && seen.size() < 200_000) {
			int[] c = q.poll();
			minX = Math.min(minX, c[0]);
			maxX = Math.max(maxX, c[0]);
			minZ = Math.min(minZ, c[1]);
			maxZ = Math.max(maxZ, c[1]);
			for (int[] d : steps) {
				int nx = c[0] + d[0], nz = c[1] + d[1];
				if (Math.abs(nx - sx) > R || Math.abs(nz - sz) > R || seen.contains(key(nx, nz))) {
					continue;
				}
				if (!w.getChunkManager().isChunkLoaded(nx >> 4, nz >> 4)) {
					continue;
				}
				if (w.getBlockState(m.set(nx, y, nz)).isOf(Blocks.FARMLAND)) {
					seen.add(key(nx, nz));
					q.add(new int[] {nx, nz});
				}
			}
		}
		if (seen.size() < 4) {
			return false;
		}
		fx0 = minX;
		fx1 = maxX;
		fz0 = minZ;
		fz1 = maxZ;
		fy = y + 1;
		return true;
	}

	private static long key(int x, int z) {
		return ((long) x << 32) ^ (z & 0xffffffffL);
	}

	/** Lane k's centre line (the "b" coordinate across the field). */
	private static int laneCentre(int k) {
		return (alongX ? fz0 : fx0) + 1 + 3 * k;
	}

	private static int aOf(int x, int z) {
		return alongX ? x : z;
	}

	private static int bOf(int x, int z) {
		return alongX ? z : x;
	}

	private static int aMin() {
		return alongX ? fx0 : fz0;
	}

	private static int aMax() {
		return alongX ? fx1 : fz1;
	}

	private static BlockPos cell(int a, int b, int y) {
		return alongX ? new BlockPos(a, y, b) : new BlockPos(b, y, a);
	}

	private static boolean isRipe(BlockState st) {
		return st.isOf(Blocks.WHEAT) && st.get(Properties.AGE_7) >= 7;
	}

	/** Farmland with nothing growing on it. */
	private static boolean isEmptyPlot(ClientWorld w, BlockPos crop) {
		return w.getBlockState(crop.down()).isOf(Blocks.FARMLAND) && w.getBlockState(crop).isAir();
	}

	private static void scan(MinecraftClient client) {
		ClientWorld w = client.world;
		total = ripe = empty = growing = unloaded = 0;
		if (laneRipe.length != laneCount) {
			laneRipe = new int[laneCount];
			laneEmpty = new int[laneCount];
			laneUnloaded = new int[laneCount];
			laneRipeMin = new int[laneCount];
			laneRipeMax = new int[laneCount];
			laneEmptyMin = new int[laneCount];
			laneEmptyMax = new int[laneCount];
		}
		Arrays.fill(laneRipe, 0);
		Arrays.fill(laneEmpty, 0);
		Arrays.fill(laneUnloaded, 0);
		Arrays.fill(laneRipeMin, Integer.MAX_VALUE);
		Arrays.fill(laneRipeMax, Integer.MIN_VALUE);
		Arrays.fill(laneEmptyMin, Integer.MAX_VALUE);
		Arrays.fill(laneEmptyMax, Integer.MIN_VALUE);
		BlockPos.Mutable m = new BlockPos.Mutable();
		int b0 = alongX ? fz0 : fx0;
		for (int x = fx0; x <= fx1; x++) {
			for (int z = fz0; z <= fz1; z++) {
				int k = Math.min(laneCount - 1, Math.max(0, (bOf(x, z) - b0) / 3));
				int a = aOf(x, z);
				if (!w.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
					unloaded++;
					laneUnloaded[k]++;
					continue;
				}
				if (!w.getBlockState(m.set(x, fy - 1, z)).isOf(Blocks.FARMLAND)) {
					continue;
				}
				total++;
				BlockState crop = w.getBlockState(m.set(x, fy, z));
				if (skip.contains(BlockPos.asLong(x, fy, z))) {
					continue;
				}
				if (isRipe(crop)) {
					ripe++;
					laneRipe[k]++;
					laneRipeMin[k] = Math.min(laneRipeMin[k], a);
					laneRipeMax[k] = Math.max(laneRipeMax[k], a);
				} else if (crop.isAir()) {
					empty++;
					laneEmpty[k]++;
					laneEmptyMin[k] = Math.min(laneEmptyMin[k], a);
					laneEmptyMax[k] = Math.max(laneEmptyMax[k], a);
				} else {
					growing++;
				}
			}
		}
		lastScan = System.nanoTime();
	}

	private static int pct(int n, int of) {
		return of <= 0 ? 0 : (int) Math.floor(100.0 * n / of);
	}

	// ================================================================ inventory

	private static boolean isTool(ItemStack s) {
		if (s.isEmpty()) {
			return false;
		}
		String name = s.getName().getString().toLowerCase(java.util.Locale.ROOT);
		if (name.contains(toolName)) {
			return true;
		}
		String id = net.minecraft.registry.Registries.ITEM.getId(s.getItem()).toString();
		if (id.contains(toolName)) {
			return true;
		}
		Object model = s.get(net.minecraft.component.DataComponentTypes.ITEM_MODEL);
		return model != null && model.toString().toLowerCase(java.util.Locale.ROOT).contains(toolName);
	}

	private static int findSlot(PlayerInventory inv, java.util.function.Predicate<ItemStack> m) {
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

	private static int count(PlayerInventory inv, net.minecraft.item.Item item) {
		int n = 0;
		for (int i = 0; i < 36; i++) {
			if (inv.getStack(i).isOf(item)) {
				n += inv.getStack(i).getCount();
			}
		}
		return n;
	}

	private static boolean hasEmptySlot(PlayerInventory inv) {
		for (int i = 0; i < 36; i++) {
			if (inv.getStack(i).isEmpty()) {
				return true;
			}
		}
		return false;
	}

	/** How many seeds to carry at most: half of the slots that aren't taken up by other things. */
	private static int seedCap(PlayerInventory inv) {
		int free = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack s = inv.getStack(i);
			if (s.isEmpty() || s.isOf(Items.WHEAT) || s.isOf(Items.WHEAT_SEEDS)) {
				free++;
			}
		}
		return Math.max(64, free / 2 * 64);
	}

	/** Puts a matching item in your hand (moving it into the hotbar if needed). False if you have none. */
	private static boolean hold(MinecraftClient client, java.util.function.Predicate<ItemStack> m, int avoidSlot) {
		ClientPlayerEntity p = client.player;
		PlayerInventory inv = p.getInventory();
		if (m.test(inv.getStack(inv.getSelectedSlot()))) {
			return true;
		}
		for (int h = 0; h < 9; h++) {
			if (m.test(inv.getStack(h))) {
				inv.setSelectedSlot(h);
				return true;
			}
		}
		int from = -1;
		for (int i = 9; i < 36 && from < 0; i++) {
			if (m.test(inv.getStack(i))) {
				from = i;
			}
		}
		if (from < 0) {
			return false;
		}
		int to = -1;
		for (int h = 0; h < 9 && to < 0; h++) {
			if (h != avoidSlot && inv.getStack(h).isEmpty()) {
				to = h;
			}
		}
		for (int h = 0; h < 9 && to < 0; h++) {
			ItemStack s = inv.getStack(h);
			if (h != avoidSlot && (s.isOf(Items.WHEAT) || s.isOf(Items.WHEAT_SEEDS))) {
				to = h;
			}
		}
		if (to < 0) {
			to = avoidSlot == 8 ? 7 : 8;
		}
		client.interactionManager.clickSlot(p.playerScreenHandler.syncId, from, to, SlotActionType.SWAP, p); // like pressing 1-9 over it
		inv.setSelectedSlot(to);
		return true;
	}

	private static int toolSlot(PlayerInventory inv) {
		for (int h = 0; h < 9; h++) {
			if (isTool(inv.getStack(h))) {
				return h;
			}
		}
		return -1;
	}

	// ================================================================ tick

	static void tick(MinecraftClient client, long now) {
		ClientPlayerEntity p = client.player;
		ClientWorld w = client.world;
		if (p == null || w == null || !haveField) {
			return;
		}
		ticks++;
		if (now - lastScan > 1_000_000_000L) {
			scan(client);
		}
		learnTick(w);
		checkTick(w, now);
		PlayerInventory inv = p.getInventory();
		switch (phase) {
			case P_START -> decide(client, now);
			case P_TOOL -> toolTick(client, now);
			case P_WAIT -> {
				releaseKeys(client);
				if (now >= nextStatusAt) {
					decide(client, now);
					if (phase == P_WAIT) {
						status(client, String.format(java.util.Locale.ROOT, "Harvest: %d%% of the field is ripe, waiting for %d%%%s",
								pct(ripe, total), ripePct, unloaded > 0 ? " (part of it isn't loaded)" : ""));
						idleLook(p);
					}
					nextStatusAt = now + 3_000_000_000L;
				}
			}
			case P_HARVEST, P_REPLANT -> {
				if (now >= nextStatusAt) {
					nextStatusAt = now + 2_000_000_000L;
					status(client, phase == P_HARVEST
							? String.format(java.util.Locale.ROOT, "Harvest: lane %d of %d, %d cut, %d ripe left, %.1f cuts/s%s", lane + 1, laneCount, cutTotal, ripe, rate,
									sweep == 1 ? ", scythe 3 wide" : sweep == 2 ? ", scythe 3 long" : "")
							: String.format(java.util.Locale.ROOT, "Harvest: replanting, %d plots empty, %d seeds", empty, count(inv, Items.WHEAT_SEEDS)));
				}
				if (phase == P_HARVEST && !hasEmptySlot(inv)) {
					startDump(client, P_HARVEST);
					return;
				}
				if (phase == P_HARVEST && !isTool(inv.getStack(inv.getSelectedSlot()))) {
					if (findSlot(inv, Harvest::isTool) < 0 && now >= noToolUntil) {
						phase = P_TOOL; // the scythe broke or is gone: get another
						startTool(client);
						return;
					}
					hold(client, Harvest::isTool, -1);
				}
				if (phase == P_REPLANT && !replantOn()) {
					endReplant(client, now, "turned off");
					return;
				}
				if (phase == P_REPLANT && !inv.getStack(inv.getSelectedSlot()).isOf(Items.WHEAT_SEEDS)) {
					if (!hold(client, s -> s.isOf(Items.WHEAT_SEEDS), toolSlot(inv))) {
						endReplant(client, now, "out of seeds");
						return;
					}
				}
				if (phase == P_HARVEST && shouldReplant(inv)) {
					saveResume(p);
					startReplant(client, now);
					return;
				}
				laneTick(client, now);
			}
			case P_DUMP -> dumpTick(client, now);
			case P_DONE -> releaseKeys(client);
			default -> phase = P_START;
		}
	}

	/** Works out what to do next. */
	private static void decide(MinecraftClient client, long now) {
		ClientPlayerEntity p = client.player;
		PlayerInventory inv = p.getInventory();
		target = null;
		if (!season && total > 0 && pct(ripe, total) >= ripePct) {
			season = true;
			harvestedSinceReplant = 0;
			KeyTimer.say(Text.literal("Harvest: " + pct(ripe, total) + "% ripe, harvesting").formatted(Formatting.GREEN));
		}
		if (season && ripe > 0) {
			if (findSlot(inv, Harvest::isTool) < 0 && now >= noToolUntil) {
				phase = P_TOOL;
				startTool(client);
				return;
			}
			phase = P_HARVEST;
			planting = false;
			lane = -1;
			return;
		}
		if (season && ripe == 0) {
			// every ripe crop is cut: replant, empty the inventory, then wait for the next one
			if (replantOn() && empty > 0 && count(inv, Items.WHEAT_SEEDS) > 0) {
				startReplant(client, now);
				return;
			}
			season = false;
			justFinished = true;
			KeyTimer.say(Text.literal("Harvest: field done (" + cutTotal + " cut, " + plantedTotal + " planted, " + trips + " trips to the stream)")
					.formatted(Formatting.GREEN));
		}
		if (justFinished && count(inv, Items.WHEAT) > 0) {
			startDump(client, P_START);
			return;
		}
		if (justFinished) {
			justFinished = false;
			if (once) {
				phase = P_DONE;
				return;
			}
		}
		if (replantOn() && empty > 0 && count(inv, Items.WHEAT_SEEDS) > 0) {
			startReplant(client, now); // plant the gaps while it grows
			return;
		}
		phase = P_WAIT;
	}

	private static void status(MinecraftClient client, String s) {
		if (client.player != null) {
			client.player.sendMessage(Text.literal(s).formatted(Formatting.GRAY), true);
		}
	}

	private static void idleLook(ClientPlayerEntity p) {
		// a small look around now and then, like someone waiting
		if (RNG.nextInt(3) == 0) {
			p.setYaw(p.getYaw() + (float) RNG.nextGaussian() * 6f);
			p.setPitch(MathHelper.clamp(p.getPitch() + (float) RNG.nextGaussian() * 3f, -30f, 70f));
		}
	}

	// ================================================================ smooth turning

	/** Turns a step towards a yaw/pitch, eased like a hand on a mouse. Returns the angle still to go. */
	private static float turn(ClientPlayerEntity p, float yawT, float pitchT, float maxStep) {
		float yaw = p.getYaw(), pitch = p.getPitch();
		float dy = MathHelper.wrapDegrees(yawT - yaw), dp = pitchT - pitch;
		float dist = (float) Math.hypot(dy, dp);
		if (dist < 0.4f) {
			return dist;
		}
		float step = Math.min(maxStep, Math.max(0.6f, dist * (0.42f + RNG.nextFloat() * 0.18f)));
		float k = step / dist;
		float ny = yaw + dy * k + (float) RNG.nextGaussian() * 0.15f;
		float np = MathHelper.clamp(pitch + dp * k + (float) RNG.nextGaussian() * 0.1f, -90f, 90f);
		p.setYaw(ny);
		p.setHeadYaw(ny);
		p.setPitch(np);
		return (float) Math.hypot(MathHelper.wrapDegrees(yawT - ny), pitchT - np);
	}

	private static float[] anglesTo(Vec3d eye, Vec3d t) {
		double dx = t.x - eye.x, dy = t.y - eye.y, dz = t.z - eye.z;
		float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
		float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
		return new float[] {yaw, pitch};
	}

	private static float turnTo(ClientPlayerEntity p, Vec3d t, float maxStep) {
		float[] a = anglesTo(p.getEyePos(), t);
		return turn(p, a[0], a[1], maxStep);
	}

	/** What the crosshair would hit right now. */
	private static BlockHitResult crosshair(MinecraftClient client) {
		ClientPlayerEntity p = client.player;
		Vec3d eye = p.getEyePos();
		Vec3d end = eye.add(p.getRotationVec(1.0f).multiply(reach(p) + 0.3));
		return client.world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
	}

	private static double reach(ClientPlayerEntity p) {
		return Math.min(4.5, p.getBlockInteractionRange());
	}

	/** Can a click at {@code aim} from where you are actually land on {@code pos}? */
	private static boolean clearShot(MinecraftClient client, BlockPos pos, Vec3d aim) {
		ClientPlayerEntity p = client.player;
		Vec3d eye = p.getEyePos();
		if (eye.distanceTo(aim) > reach(p) - 0.2) {
			return false;
		}
		Vec3d end = eye.add(aim.subtract(eye).multiply(1.02));
		BlockHitResult hit = client.world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
		return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos);
	}

	// ================================================================ lanes (cutting and planting)

	private static boolean laneHasWork(int k) {
		return planting ? laneEmpty[k] > 0 : laneRipe[k] > 0 || (laneUnloaded[k] > 0 && season);
	}

	private static int workMin(int k) {
		int v = planting ? laneEmptyMin[k] : laneRipeMin[k];
		return laneUnloaded[k] > 0 && !planting ? aMin() : v;
	}

	private static int workMax(int k) {
		int v = planting ? laneEmptyMax[k] : laneRipeMax[k];
		return laneUnloaded[k] > 0 && !planting ? aMax() : v;
	}

	/** Chooses the next lane: the nearest one with work, entered from its nearer end. */
	private static boolean pickLane(MinecraftClient client) {
		ClientPlayerEntity p = client.player;
		double pa = alongX ? p.getX() : p.getZ(), pb = alongX ? p.getZ() : p.getX();
		int best = -1;
		double bestCost = Double.MAX_VALUE;
		int bestDir = 1;
		double bestStart = 0;
		for (int k = 0; k < laneCount; k++) {
			if (!laneHasWork(k)) {
				continue;
			}
			int lo = workMin(k), hi = workMax(k);
			if (lo > hi) {
				continue;
			}
			double cb = laneCentre(k) + 0.5;
			double toLo = Math.abs(pa - lo) + Math.abs(pb - cb) * 1.3;
			double toHi = Math.abs(pa - hi) + Math.abs(pb - cb) * 1.3;
			double c = Math.min(toLo, toHi);
			if (c < bestCost) {
				bestCost = c;
				best = k;
				bestDir = toLo <= toHi ? 1 : -1;
				bestStart = toLo <= toHi ? lo - 1.0 : hi + 1.0;
			}
		}
		if (best < 0) {
			return false;
		}
		enterLane(client, best, bestDir, bestStart);
		return true;
	}

	private static void enterLane(MinecraftClient client, int k, int dir, double startA) {
		lane = k;
		laneDir = dir;
		laneProgressA = -1e9;
		laneProgressAt = System.nanoTime();
		laneEnd = dir > 0 ? workMax(k) + 0.5 : workMin(k) + 0.5;
		startA = MathHelper.clamp(startA, aMin() + 0.5, aMax() + 0.5);
		double cb = laneCentre(k) + 0.5;
		cb = Math.min(cb, (alongX ? fz1 : fx1) + 0.5);
		goalX = alongX ? startA : cb;
		goalZ = alongX ? cb : startA;
		ClientPlayerEntity p = client.player;
		double far = Math.hypot(goalX - p.getX(), goalZ - p.getZ());
		laneEntering = far > 2.0;
		if (laneEntering && !makePath(client, goalX, goalZ)) {
			laneEntering = false; // no path (e.g. you're already inside the field): just walk there directly
		}
		target = null;
	}

	private static void saveResume(ClientPlayerEntity p) {
		if (lane >= 0 && !planting) {
			resumeLane = lane;
			resumeDir = laneDir;
			resumeA = alongX ? p.getX() : p.getZ();
		}
	}

	private static void laneTick(MinecraftClient client, long now) {
		ClientPlayerEntity p = client.player;
		if (lane < 0 || lane >= laneCount) {
			if (resumeLane >= 0 && !planting && resumeLane < laneCount && laneRipe[resumeLane] > 0) {
				int k = resumeLane;
				resumeLane = -1;
				enterLane(client, k, resumeDir, resumeA - resumeDir * 1.5);
				return;
			}
			resumeLane = -1;
			if (!pickLane(client)) {
				releaseKeys(client);
				if (planting) {
					endReplant(client, now, "every gap is planted");
				} else {
					phase = P_START; // nothing ripe left
				}
			}
			return;
		}
		if (laneEntering) {
			int r = followPath(client, now, true);
			if (r == 1) {
				return;
			}
			laneEntering = false;
			if (r < 0) {
				lane = -1; // couldn't get there: try something else
				return;
			}
		}
		double pa = alongX ? p.getX() : p.getZ(), pb = alongX ? p.getZ() : p.getX();
		int cb = laneCentre(lane);
		// targets in this lane around you
		BlockPos best = null;
		Vec3d bestAim = null;
		double bestScore = Double.MAX_VALUE, minRel = Double.MAX_VALUE;
		int lo = (int) Math.floor(pa) - 3, hi = (int) Math.floor(pa) + 6;
		if (laneDir < 0) {
			lo = (int) Math.floor(pa) - 6;
			hi = (int) Math.floor(pa) + 3;
		}
		ClientWorld w = client.world;
		// the way along the lane, not where your head points right now: scoring by the head made two crops
		// swap places as best while turning between them, so the head flicked back and forth
		Direction facing = alongX ? (laneDir > 0 ? Direction.EAST : Direction.WEST) : (laneDir > 0 ? Direction.SOUTH : Direction.NORTH);
		double targetScore = Double.MAX_VALUE;
		if (target != null && now - targetSince > 2_000_000_000L) {
			avoidUntil.put(target.asLong(), now + 3_000_000_000L); // couldn't get onto it: others first for a moment
			target = null;
		}
		for (int a = Math.max(lo, aMin()); a <= Math.min(hi, aMax()); a++) {
			for (int b = cb - 1; b <= cb + 1; b++) {
				if (b < (alongX ? fz0 : fx0) || b > (alongX ? fz1 : fx1)) {
					continue;
				}
				BlockPos c = cell(a, b, fy);
				if (skip.contains(c.asLong()) || isPending(c)) {
					continue;
				}
				boolean work = planting ? isEmptyPlot(w, c) : isRipe(w.getBlockState(c));
				if (!work) {
					continue;
				}
				Long avoid = avoidUntil.get(c.asLong());
				if (avoid != null && avoid > now) {
					continue;
				}
				double rel = (a + 0.5 - pa) * laneDir;
				minRel = Math.min(minRel, rel);
				Vec3d aim = planting ? new Vec3d(c.getX() + 0.5, fy - 1 + 0.9375, c.getZ() + 0.5)
						: new Vec3d(c.getX() + 0.5, fy + 0.85, c.getZ() + 0.5);
				if (p.getEyePos().distanceTo(aim) > reach(p) - 0.25) {
					continue;
				}
				// behind you first (so nothing gets left), the middle row before the sides, bigger cuts first
				int gain = planting ? 1 : gain(w, c, facing);
				double score = rel + (b == cb ? 0 : 0.6) - gain * 0.45;
				if (rel < 0.3 && rel > -0.3 && Math.abs(b + 0.5 - pb) < 0.5) {
					score += 1.5; // right under your feet: awkward, do it last
				}
				if (c.equals(target) && clearShot(client, planting ? c.down() : c, aim)) {
					targetScore = score;
				}
				if (score < bestScore && clearShot(client, planting ? c.down() : c, aim)) {
					bestScore = score;
					best = c;
					bestAim = aim;
				}
			}
		}
		// walking: keep going while everything left is ahead of you; stop when something would be left behind
		boolean go = minRel > 0.7;
		boolean pastEnd = (pa - laneEnd) * laneDir > 0;
		if (target != null && targetScore != Double.MAX_VALUE && bestScore > targetScore - 1.0) {
			best = target; // stick with the one you're turning to unless another is clearly better
			bestAim = targetAim;
		}
		if (best == null && pastEnd) {
			releaseKeys(client);
			leftovers(w, cb);
			lane = -1; // lane done
			return;
		}
		if (best == null && minRel < 0.7) {
			go = true; // what's left isn't reachable from here: move along
		}
		if (go) {
			if (Math.abs(pa - laneProgressA) > 0.3) {
				laneProgressA = pa;
				laneProgressAt = now;
			} else if (now - laneProgressAt > 2_500_000_000L) {
				releaseKeys(client); // walked into something: call this lane done
				leftovers(w, cb);
				lane = -1;
				return;
			}
		} else {
			laneProgressA = pa;
			laneProgressAt = now;
		}
		boolean sprint = best == null && minRel > 7;
		double tb = Math.min(cb, alongX ? fz1 : fx1) + 0.5;
		steerLane(client, go, sprint, tb);
		if (best != null) {
			if (!best.equals(target)) {
				target = best;
				targetAim = bestAim;
				targetSince = now;
			}
			float left = turnTo(p, targetAim, 26f);
			if (now < pauseUntil || now < nextHitAt || left > 2.5f) {
				return;
			}
			BlockHitResult hit = crosshair(client);
			if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(planting ? target.down() : target)
					|| (planting && hit.getSide() != Direction.UP)) {
				return; // not on it yet
			}
			if (planting) {
				client.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(hit.getPos(), Direction.UP, target.down(), false));
				p.swingHand(Hand.MAIN_HAND);
				pendingChecks.add(new long[] {target.asLong(), ticks + 12, 1});
			} else {
				noteSweep(w, target, Direction.fromHorizontalDegrees(p.getYaw()));
				client.interactionManager.attackBlock(target, hit.getSide());
				p.swingHand(Hand.MAIN_HAND);
				pendingChecks.add(new long[] {target.asLong(), ticks + 12, 0});
			}
			scheduleNextHit(now);
			target = null;
		} else {
			// nothing to click: look where you're going
			float yaw = alongX ? (laneDir > 0 ? -90f : 90f) : (laneDir > 0 ? 0f : 180f);
			turn(p, yaw, 32f + (float) RNG.nextGaussian() * 2f, 14f);
		}
	}

	/** Whatever is still left in a finished lane couldn't be done from it: after 3 passes, leave it. */
	private static void leftovers(ClientWorld w, int cb) {
		for (int a = aMin(); a <= aMax(); a++) {
			for (int b = cb - 1; b <= cb + 1; b++) {
				if (b < (alongX ? fz0 : fx0) || b > (alongX ? fz1 : fx1)) {
					continue;
				}
				BlockPos c = cell(a, b, fy);
				if (!w.getChunkManager().isChunkLoaded(c.getX() >> 4, c.getZ() >> 4) || skip.contains(c.asLong())) {
					continue;
				}
				boolean work = planting ? isEmptyPlot(w, c) : isRipe(w.getBlockState(c));
				if (work && fails.merge(c.asLong(), 1, Integer::sum) >= 3) {
					skip.add(c.asLong());
				}
			}
		}
	}

	/** Walk along the lane (or stand still), keeping to its middle. */
	private static void steerLane(MinecraftClient client, boolean go, boolean sprint, double tb) {
		ClientPlayerEntity p = client.player;
		double pb = alongX ? p.getZ() : p.getX();
		double da = go ? laneDir : 0;
		double db = MathHelper.clamp((tb - pb) * 1.2, -0.8, 0.8);
		if (!go && Math.abs(tb - pb) < 0.35) {
			db = 0;
		}
		double dx = alongX ? da : db, dz = alongX ? db : da;
		pressToward(client, dx, dz, 0.3);
		client.options.sprintKey.setPressed(sprint && go);
	}

	/** Presses the WASD keys that move you along (dx, dz), whichever way you're looking. */
	private static void pressToward(MinecraftClient client, double dx, double dz, double threshold) {
		ClientPlayerEntity p = client.player;
		double len = Math.hypot(dx, dz);
		if (len < 1e-4) {
			KeyTimer.setWalkKeys(client, false, false, false, false);
			return;
		}
		double yaw = Math.toRadians(p.getYaw());
		double fx = -Math.sin(yaw), fz = Math.cos(yaw), lx = Math.cos(yaw), lz = Math.sin(yaw);
		double fwd = (dx * fx + dz * fz) / len, left = (dx * lx + dz * lz) / len;
		KeyTimer.setWalkKeys(client, fwd > threshold, left > threshold, fwd < -threshold, left < -threshold);
	}

	private static void scheduleNextHit(long now) {
		double interval = 1.0 / rate;
		double jitter = interval * (0.75 + RNG.nextDouble() * 0.6);
		nextHitAt = now + (long) (jitter * 1e9);
		if (--hitsUntilPause <= 0) {
			// a short break now and then
			hitsUntilPause = 25 + RNG.nextInt(45);
			pauseUntil = now + (long) ((0.35 + RNG.nextDouble() * 0.9) * 1e9);
		}
	}

	private static boolean isPending(BlockPos c) {
		long l = c.asLong();
		for (long[] e : pendingChecks) {
			if (e[0] == l) {
				return true;
			}
		}
		return false;
	}

	/** After a click: did it work? Retries a few times, then gives up on that block; also tunes the speed. */
	private static void checkTick(ClientWorld w, long now) {
		while (!pendingChecks.isEmpty() && pendingChecks.peek()[1] <= ticks) {
			long[] e = pendingChecks.poll();
			BlockPos c = BlockPos.fromLong(e[0]);
			boolean ok = e[2] == 0 ? !isRipe(w.getBlockState(c)) : !w.getBlockState(c).isAir();
			if (e[2] == 0) {
				recentHits++;
				if (!ok) {
					recentRejects++;
				}
				if (recentHits >= 20) {
					if (recentRejects >= 3) {
						rate = Math.max(2.5, rate * 0.8); // the server is pushing back: slow down
					} else if (recentRejects == 0) {
						rate = Math.min(6.5, rate + 0.25);
					}
					recentHits = 0;
					recentRejects = 0;
				}
			}
			if (ok) {
				fails.remove(e[0]);
				if (e[2] == 0) {
					cutTotal++;
					harvestedSinceReplant++;
				} else {
					plantedTotal++;
				}
			} else if (fails.merge(e[0], 1, Integer::sum) >= 3) {
				skip.add(e[0]); // won't break / won't plant: leave it
			}
		}
	}

	// ================================================================ learning the scythe

	private static int gain(ClientWorld w, BlockPos c, Direction facing) {
		int s = sweep == 0 ? 1 : sweep; // until it's learned, assume the cut goes sideways
		if (s == 3) {
			return 1;
		}
		Direction side = s == 1 ? facing.rotateYClockwise() : facing;
		int g = 1;
		if (isRipe(w.getBlockState(c.offset(side)))) {
			g++;
		}
		if (isRipe(w.getBlockState(c.offset(side.getOpposite())))) {
			g++;
		}
		return g;
	}

	private static void noteSweep(ClientWorld w, BlockPos c, Direction facing) {
		if (sweep != 0 && learnSamples > 60) {
			return; // learned
		}
		Direction r = facing.rotateYClockwise();
		int mask = 0;
		if (isRipe(w.getBlockState(c.offset(r)))) mask |= 1;
		if (isRipe(w.getBlockState(c.offset(r.getOpposite())))) mask |= 2;
		if (isRipe(w.getBlockState(c.offset(facing)))) mask |= 4;
		if (isRipe(w.getBlockState(c.offset(facing.getOpposite())))) mask |= 8;
		if (mask != 0) {
			sweepChecks.add(new long[] {c.asLong(), facing.getHorizontalQuarterTurns(), ticks + 8, mask});
		}
	}

	private static void learnTick(ClientWorld w) {
		while (!sweepChecks.isEmpty() && sweepChecks.peek()[2] <= ticks) {
			long[] e = sweepChecks.poll();
			BlockPos c = BlockPos.fromLong(e[0]);
			if (isRipe(w.getBlockState(c))) {
				continue; // the hit itself didn't work: tells us nothing
			}
			Direction f = Direction.fromHorizontalQuarterTurns((int) e[1]);
			Direction r = f.rotateYClockwise();
			int mask = (int) e[3];
			int side = 0, line = 0, sideCould = 0, lineCould = 0;
			if ((mask & 1) != 0) { sideCould++; if (!isRipe(w.getBlockState(c.offset(r)))) side++; }
			if ((mask & 2) != 0) { sideCould++; if (!isRipe(w.getBlockState(c.offset(r.getOpposite())))) side++; }
			if ((mask & 4) != 0) { lineCould++; if (!isRipe(w.getBlockState(c.offset(f)))) line++; }
			if ((mask & 8) != 0) { lineCould++; if (!isRipe(w.getBlockState(c.offset(f.getOpposite())))) line++; }
			if (sideCould + lineCould == 0) {
				continue;
			}
			sideBreaks += side;
			lineBreaks += line;
			learnSamples++;
			int before = sweep;
			if (learnSamples >= 6) {
				if (sideBreaks + lineBreaks < learnSamples / 3) {
					sweep = 3; // nothing else breaks: no scythe effect
				} else {
					sweep = sideBreaks >= lineBreaks ? 1 : 2;
				}
			}
			if (sweep != before && before == 0) {
				KeyTimer.say(Text.literal("Harvest: learned the cut is " + (sweep == 1 ? "3 wide (left to right)"
						: sweep == 2 ? "3 long (front to back)" : "just 1 block") + " with what you're holding").formatted(Formatting.AQUA));
			}
		}
	}

	// ================================================================ replanting

	/** /keytimer harvest replant on|off (on by default). */
	static boolean replantOn() {
		return KeyTimer.config().harvestReplant;
	}

	private static boolean shouldReplant(PlayerInventory inv) {
		if (!replantOn()) {
			return false;
		}
		if (empty <= 0 || count(inv, Items.WHEAT_SEEDS) == 0) {
			return false;
		}
		int batch = Math.min(Math.max(1, (int) Math.ceil(total * replantPct / 100.0)), seedCap(inv));
		return empty >= batch && harvestedSinceReplant >= Math.min(batch, (int) Math.ceil(total * replantPct / 100.0));
	}

	private static void startReplant(MinecraftClient client, long now) {
		phase = P_REPLANT;
		planting = true;
		lane = -1;
		target = null;
		releaseKeys(client);
		status(client, "Harvest: replanting " + empty + " plots");
	}

	private static void endReplant(MinecraftClient client, long now, String why) {
		planting = false;
		lane = -1;
		target = null;
		harvestedSinceReplant = 0;
		releaseKeys(client);
		scan(client);
		phase = P_START;
		if (season && ripe > 0) {
			phase = P_HARVEST; // back to cutting where you left off
		} else {
			decide(client, now);
		}
		if ("out of seeds".equals(why) && empty > 0) {
			status(client, "Harvest: out of seeds, " + empty + " plots still empty");
		}
	}

	// ================================================================ dumping into the stream

	private static void startDump(MinecraftClient client, int then) {
		saveResume(client.player);
		afterDump = then;
		phase = P_DUMP;
		dumpStage = 0;
		target = null;
		releaseKeys(client);
		if (!planDump(client)) {
			KeyTimer.say(Text.literal("Harvest: inventory full but there's no water stream I can walk to next to the field. Stopping.")
					.formatted(Formatting.RED));
			fail();
		}
	}

	/** Finds a spot right next to the stream (south of the field first) and the way there. */
	private static boolean planDump(MinecraftClient client) {
		ClientWorld w = client.world;
		Grid g = grid(client);
		BlockPos.Mutable m = new BlockPos.Mutable();
		double best = Double.MAX_VALUE;
		int bestCell = -1;
		Vec3d bestAim = null;
		for (int pass = 0; pass < 2 && bestCell < 0; pass++) {
			int zlo = pass == 0 ? fz1 + 1 : fz0 - 7, zhi = pass == 0 ? fz1 + 7 : fz1 + 7;
			int xlo = fx0 - (pass == 0 ? 2 : 7), xhi = fx1 + (pass == 0 ? 2 : 7);
			for (int x = xlo; x <= xhi; x++) {
				for (int z = zlo; z <= zhi; z++) {
					if (pass == 1 && x >= fx0 && x <= fx1 && z >= fz0 && z <= fz1) {
						continue;
					}
					for (int y = fy - 2; y <= fy; y++) {
						if (w.getFluidState(m.set(x, y, z)).isEmpty() || !w.getFluidState(m).isIn(net.minecraft.registry.tag.FluidTags.WATER)) {
							continue;
						}
						for (Direction d : new Direction[] {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
							int sx = x + d.getOffsetX(), sz = z + d.getOffsetZ();
							int c = g.index(sx, sz);
							if (c < 0 || g.dist[c] == Double.MAX_VALUE || badDumpSpots.contains(key(sx, sz))) {
								continue;
							}
							// prefer spots on the near side of the stream
							double cost = g.dist[c] + (pass == 0 && d != Direction.NORTH ? 3 : 0);
							if (cost < best) {
								best = cost;
								bestCell = c;
								bestAim = new Vec3d(x + 0.5, y + 0.9, z + 0.5);
							}
						}
					}
				}
			}
		}
		if (bestCell < 0) {
			return false;
		}
		dumpAim = bestAim;
		g.pathTo(bestCell);
		return true;
	}

	private static void dumpTick(MinecraftClient client, long now) {
		ClientPlayerEntity p = client.player;
		PlayerInventory inv = p.getInventory();
		switch (dumpStage) {
			case 0 -> { // walk there
				int r = followPath(client, now, false);
				if (r == 1) {
					return;
				}
				if (r < 0) {
					badDumpSpots.add(key((int) Math.floor(goalX), (int) Math.floor(goalZ)));
					if (++pathFails > 4 || !planDump(client)) {
						KeyTimer.say(Text.literal("Harvest: couldn't get to the stream. Stopping.").formatted(Formatting.RED));
						fail();
					}
					return;
				}
				pathFails = 0;
				dumpStage = 1;
				dumpDelay = 6 + RNG.nextInt(6);
			}
			case 1 -> { // stop and face the water
				releaseKeys(client);
				float left = turnTo(p, dumpAim, 18f);
				if (dumpDelay > 0) {
					dumpDelay--;
					return;
				}
				if (left < 3f) {
					dumpStage = 2;
					dumpDelay = 2;
				}
			}
			case 2 -> { // throw stacks in, one every few ticks
				turnTo(p, dumpAim, 6f);
				if (dumpDelay > 0) {
					dumpDelay--;
					return;
				}
				int reserve = replantOn() ? Math.min(seedCap(inv), empty + (season ? 128 : 0)) : 0; // not replanting: throw all the seeds in too
				int seeds = count(inv, Items.WHEAT_SEEDS);
				int slot = -1;
				for (int i = 0; i < 36 && slot < 0; i++) {
					if (inv.getStack(i).isOf(Items.WHEAT)) {
						slot = i;
					}
				}
				if (slot < 0 && seeds > reserve) {
					// the smallest seed stack that still leaves enough for replanting
					int smallest = Integer.MAX_VALUE;
					for (int i = 0; i < 36; i++) {
						ItemStack s = inv.getStack(i);
						if (s.isOf(Items.WHEAT_SEEDS) && seeds - s.getCount() >= reserve && s.getCount() < smallest) {
							smallest = s.getCount();
							slot = i;
						}
					}
				}
				if (slot < 0) {
					trips++;
					dumpStage = 3;
					dumpDelay = 8 + RNG.nextInt(10);
					return;
				}
				client.interactionManager.clickSlot(p.playerScreenHandler.syncId, slot < 9 ? 36 + slot : slot, 1, SlotActionType.THROW, p);
				dumpDelay = 3 + RNG.nextInt(4);
			}
			default -> { // done: back to work
				if (dumpDelay > 0) {
					dumpDelay--;
					return;
				}
				scan(client);
				if (!hasEmptySlot(inv)) {
					KeyTimer.say(Text.literal("Harvest: the inventory is still full after emptying wheat into the stream (other items are filling it). Stopping.")
							.formatted(Formatting.RED));
					fail();
					return;
				}
				if (afterDump == P_HARVEST && season && ripe > 0) {
					phase = P_HARVEST;
					planting = false;
					lane = -1;
				} else {
					phase = P_START;
				}
			}
		}
	}

	// ================================================================ getting the scythe

	private static void startTool(MinecraftClient client) {
		toolStage = 0;
		chest = null;
		releaseKeys(client);
	}

	private static boolean chestOpen(MinecraftClient client) {
		return client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>
				&& !(client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.InventoryScreen);
	}

	/** The nearest chest (north side first) you haven't found empty, with a spot to open it from. */
	private static boolean planChest(MinecraftClient client) {
		ClientWorld w = client.world;
		Grid g = grid(client);
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int pass = 0; pass < 2; pass++) {
			List<double[]> cands = new ArrayList<>();
			int zlo = pass == 0 ? fz0 - 6 : fz0 - 7, zhi = pass == 0 ? fz0 - 1 : fz1 + 7;
			for (int x = fx0 - 3; x <= fx1 + 3; x++) {
				for (int z = zlo; z <= zhi; z++) {
					if (pass == 1 && z >= fz0 - 6 && z <= fz0 - 1) {
						continue;
					}
					for (int y = fy - 2; y <= fy + 2; y++) {
						m.set(x, y, z);
						if (emptyChests.contains(m.asLong()) || !KeyTimer.isChest(w.getBlockState(m))) {
							continue;
						}
						for (int i = -4; i <= 4; i++) {
							for (int k = -4; k <= 4; k++) {
								int c = g.index(x + i, z + k);
								if (c < 0 || g.dist[c] == Double.MAX_VALUE) {
									continue;
								}
								double ex = x + i + 0.5, ez = z + k + 0.5, ey = fy + 1.62;
								double nx = Math.max(x, Math.min(x + 1, ex)) - ex;
								double ny = Math.max(y, Math.min(y + 0.875, ey)) - ey;
								double nz = Math.max(z, Math.min(z + 1, ez)) - ez;
								double rd = Math.sqrt(nx * nx + ny * ny + nz * nz);
								if (rd > 3.8) {
									continue;
								}
								cands.add(new double[] {g.dist[c] + rd * 0.3, x, y, z, c});
							}
						}
					}
				}
			}
			cands.sort((a, b) -> Double.compare(a[0], b[0]));
			int tests = 0;
			for (double[] c : cands) {
				if (tests++ > 2000) {
					break;
				}
				BlockPos ch = new BlockPos((int) c[1], (int) c[2], (int) c[3]);
				int cell = (int) c[4];
				Vec3d eye = new Vec3d(g.x0 + cell / g.sz + 0.5, fy + 1.62, g.z0 + cell % g.sz + 0.5);
				Vec3d aim = KeyTimer.lootAimPoint(client, ch, eye);
				if (aim == null) {
					continue;
				}
				chest = ch;
				chestAim = aim;
				g.pathTo(cell);
				return true;
			}
		}
		return false;
	}

	private static void markEmpty(ClientWorld w, BlockPos c) {
		emptyChests.add(c.asLong());
		BlockPos o = KeyTimer.otherHalf(w.getBlockState(c), c);
		if (o != null) {
			emptyChests.add(o.asLong());
		}
	}

	private static void noTool(MinecraftClient client, long now) {
		if (!warnedNoTool) {
			KeyTimer.say(Text.literal("Harvest: no " + toolName + " in any chest I can reach, so I'll harvest by hand for now (checking again in 10 min)")
					.formatted(Formatting.YELLOW));
			warnedNoTool = true;
		}
		noToolUntil = now + 600_000_000_000L;
		emptyChests.clear();
		if (chestOpen(client)) {
			client.player.closeHandledScreen();
		}
		phase = P_START;
		decide(client, now);
	}

	private static void toolTick(MinecraftClient client, long now) {
		ClientPlayerEntity p = client.player;
		ClientWorld w = client.world;
		if (findSlot(p.getInventory(), Harvest::isTool) >= 0 && !chestOpen(client)) {
			warnedNoTool = false;
			phase = P_START;
			decide(client, now);
			return;
		}
		switch (toolStage) {
			case 0 -> {
				if (!planChest(client)) {
					noTool(client, now);
					return;
				}
				toolStage = 1;
			}
			case 1 -> {
				int r = followPath(client, now, false);
				if (r == 1) {
					if (path.size() - pathIndex < 3 && chestAim != null) {
						turnTo(p, chestAim, 12f); // start looking at it on the last steps
					}
					return;
				}
				if (r < 0) {
					markEmpty(w, chest); // can't get to it: try another
					toolStage = 0;
					return;
				}
				toolStage = 2;
				toolTicks = 0;
				toolTries = 0;
			}
			case 2 -> { // stop, look at it
				releaseKeys(client);
				Vec3d aim = KeyTimer.lootAimPoint(client, chest, p.getEyePos());
				float left = turnTo(p, aim != null ? aim : chestAim, 20f);
				net.minecraft.util.math.Vec3d v = p.getVelocity();
				if (toolTicks++ < 30 && (left > 2f || v.x * v.x + v.z * v.z > 0.0025)) {
					return;
				}
				BlockHitResult hit = crosshair(client);
				if (hit.getType() == HitResult.Type.BLOCK && KeyTimer.isChest(w.getBlockState(hit.getBlockPos()))) {
					chest = hit.getBlockPos().toImmutable();
					client.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
					p.swingHand(Hand.MAIN_HAND);
					toolStage = 3;
					toolTicks = 0;
				} else if (++toolTries > 3) {
					markEmpty(w, chest);
					toolStage = 0;
				} else {
					toolTicks = 0;
				}
			}
			case 3 -> { // wait for it to open
				if (chestOpen(client)) {
					toolStage = 4;
					toolTicks = 0;
					return;
				}
				if (toolTicks++ > 30) {
					if (++toolTries > 3) {
						markEmpty(w, chest);
						toolStage = 0;
					} else {
						toolStage = 2;
						toolTicks = 0;
					}
				}
			}
			case 4 -> { // take one scythe
				if (!chestOpen(client)) {
					toolStage = 0;
					return;
				}
				if (toolTicks++ < 6 + RNG.nextInt(4)) {
					return; // let the contents arrive, and don't grab instantly
				}
				net.minecraft.screen.ScreenHandler h = p.currentScreenHandler;
				for (net.minecraft.screen.slot.Slot s : h.slots) {
					if (s.inventory != p.getInventory() && s.hasStack() && isTool(s.getStack())) {
						client.interactionManager.clickSlot(h.syncId, s.id, 0, SlotActionType.QUICK_MOVE, p);
						toolStage = 5;
						toolTicks = 0;
						return;
					}
				}
				if (toolTicks > 20) {
					markEmpty(w, chest); // none in this one: look at another
					p.closeHandledScreen();
					toolStage = 0;
				}
			}
			default -> {
				if (toolTicks++ < 4 + RNG.nextInt(4)) {
					return;
				}
				if (chestOpen(client)) {
					p.closeHandledScreen();
				}
				KeyTimer.say(Text.literal("Harvest: got a " + toolName + " from the chest").formatted(Formatting.GREEN));
				phase = P_START;
			}
		}
	}

	// ================================================================ walking paths

	/** Walking grid on the field's level, a bit bigger than the field. */
	private static final class Grid {
		int x0, z0, sx, sz;
		boolean[] ok;
		double[] dist;
		int[] prev;

		int index(int x, int z) {
			int i = x - x0, k = z - z0;
			return i < 0 || k < 0 || i >= sx || k >= sz ? -1 : i * sz + k;
		}

		void pathTo(int target) {
			ArrayDeque<double[]> rev = new ArrayDeque<>();
			for (int c = target; c >= 0; c = prev[c]) {
				rev.addFirst(new double[] {x0 + c / sz + 0.5, z0 + c % sz + 0.5});
			}
			path.clear();
			path.addAll(rev);
			if (path.size() > 1) {
				path.remove(0);
			}
			pathIndex = 0;
			pathBest = Double.MAX_VALUE;
			pathBestAt = System.nanoTime();
			double[] last = path.isEmpty() ? new double[] {x0 + target / sz + 0.5, z0 + target % sz + 0.5} : path.get(path.size() - 1);
			goalX = last[0];
			goalZ = last[1];
		}
	}

	private static boolean walkable(ClientWorld w, int x, int y, int z) {
		BlockPos feet = new BlockPos(x, y, z), head = feet.up(), below = feet.down();
		if (!w.getFluidState(feet).isEmpty() || !w.getFluidState(below).isEmpty()) {
			return false;
		}
		BlockState bs = w.getBlockState(below);
		if (bs.isOf(Blocks.LAVA) || bs.isOf(Blocks.MAGMA_BLOCK) || bs.isOf(Blocks.CAMPFIRE)) {
			return false;
		}
		return w.getBlockState(feet).getCollisionShape(w, feet).isEmpty()
				&& w.getBlockState(head).getCollisionShape(w, head).isEmpty()
				&& !bs.getCollisionShape(w, below).isEmpty();
	}

	private static Grid grid(MinecraftClient client) {
		ClientWorld w = client.world;
		ClientPlayerEntity p = client.player;
		Grid g = new Grid();
		g.x0 = fx0 - 8;
		g.z0 = fz0 - 8;
		g.sx = fx1 - fx0 + 17;
		g.sz = fz1 - fz0 + 17;
		int n = g.sx * g.sz;
		g.ok = new boolean[n];
		g.dist = new double[n];
		g.prev = new int[n];
		for (int i = 0; i < g.sx; i++) {
			for (int k = 0; k < g.sz; k++) {
				int x = g.x0 + i, z = g.z0 + k;
				g.ok[i * g.sz + k] = w.getChunkManager().isChunkLoaded(x >> 4, z >> 4) && walkable(w, x, fy, z);
			}
		}
		Arrays.fill(g.dist, Double.MAX_VALUE);
		Arrays.fill(g.prev, -1);
		int start = g.index((int) Math.floor(p.getX()), (int) Math.floor(p.getZ()));
		if (start < 0) {
			return g;
		}
		g.ok[start] = true;
		g.dist[start] = 0;
		PriorityQueue<double[]> q = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
		q.add(new double[] {0, start});
		int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
		while (!q.isEmpty()) {
			double[] cur = q.poll();
			int c = (int) cur[1];
			if (cur[0] > g.dist[c]) {
				continue;
			}
			int ci = c / g.sz, ck = c % g.sz;
			for (int[] d : dirs) {
				int ni = ci + d[0], nk = ck + d[1];
				if (ni < 0 || nk < 0 || ni >= g.sx || nk >= g.sz || !g.ok[ni * g.sz + nk]) {
					continue;
				}
				if (d[0] != 0 && d[1] != 0 && (!g.ok[ni * g.sz + ck] || !g.ok[ci * g.sz + nk])) {
					continue;
				}
				double nd = g.dist[c] + (d[0] != 0 && d[1] != 0 ? 1.4142 : 1.0);
				int ni2 = ni * g.sz + nk;
				if (nd < g.dist[ni2] - 1e-9) {
					g.dist[ni2] = nd;
					g.prev[ni2] = c;
					q.add(new double[] {nd, ni2});
				}
			}
		}
		return g;
	}

	private static boolean makePath(MinecraftClient client, double tx, double tz) {
		Grid g = grid(client);
		int c = g.index((int) Math.floor(tx), (int) Math.floor(tz));
		if (c < 0 || g.dist[c] == Double.MAX_VALUE) {
			return false;
		}
		g.pathTo(c);
		goalX = tx;
		goalZ = tz;
		return true;
	}

	/** Walks along the path, looking where it's going. 1 = walking, 0 = there, -1 = stuck. */
	private static int followPath(MinecraftClient client, long now, boolean loose) {
		ClientPlayerEntity p = client.player;
		if (pathIndex >= path.size()) {
			releaseKeys(client);
			return 0;
		}
		double[] t = path.get(pathIndex);
		boolean last = pathIndex == path.size() - 1;
		double x = p.getX(), z = p.getZ();
		double dist = Math.hypot(t[0] - x, t[1] - z);
		Vec3d v = p.getVelocity();
		if (dist < pathBest - 0.05) {
			pathBest = dist;
			pathBestAt = now;
		}
		if (!last && dist < 0.6) {
			pathIndex++;
			pathBest = Double.MAX_VALUE;
			pathBestAt = now;
			return 1;
		}
		if (last && (dist < (loose ? 0.6 : 0.3)) && (loose || v.x * v.x + v.z * v.z < 0.0009)) {
			releaseKeys(client);
			return 0;
		}
		if (now - pathBestAt > 3_000_000_000L) {
			releaseKeys(client);
			return -1;
		}
		// look a couple of points ahead, like a person walking
		double[] look = path.get(Math.min(path.size() - 1, pathIndex + 2));
		float[] ang = anglesTo(p.getEyePos(), new Vec3d(look[0], fy + 0.6, look[1]));
		if (Math.hypot(look[0] - x, look[1] - z) > 0.8) {
			turn(p, ang[0], MathHelper.clamp(ang[1], 8f, 40f), 16f);
		}
		double px = t[0] - x, pz = t[1] - z;
		if (last && !loose) {
			px -= v.x * 2.2;
			pz -= v.z * 2.2;
		}
		pressToward(client, px, pz, last ? 0.2 : 0.38);
		int remaining = path.size() - pathIndex;
		client.options.sprintKey.setPressed(remaining > 8);
		// never jumps: jumping on farmland tramples it
		return 1;
	}
}
