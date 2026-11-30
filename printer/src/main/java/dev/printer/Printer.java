package dev.printer;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.state.property.Property;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.lwjgl.glfw.GLFW;

import java.util.Set;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * A schematic printer for Litematica: while it's on, it places the blocks of your placed schematic
 * that are within reach and missing in the world. It finds the right item (hotbar first, then the
 * inventory), works out which way to face and which side to click so the block ends up the same as
 * in the schematic (stairs, logs, slabs, ...), and places a few blocks a second.
 */
public final class Printer implements ClientModInitializer {
	/** Block-state properties that depend on how a block is placed (the rest come from neighbours). */
	private static final Set<String> PLACEMENT_PROPS = Set.of("facing", "axis", "half", "type", "rotation", "face",
			"hinge", "attachment", "orientation", "hanging", "vertical_direction", "tilt");

	private static KeyBinding toggleKey;
	private static boolean enabled;
	/** Blocks placed per second, and how far to reach. */
	private static double perSecond = 6;
	private static double range = 4.5;
	/** Hotbar slot (0-8) the printer swaps items into when they're not in the hotbar. */
	private static int swapSlot = 8;

	private static double budget;
	private static int closeInventoryIn = -1;

	@Override
	public void onInitializeClient() {
		KeyBinding.Category category = KeyBinding.Category.create(Identifier.of("printer", "main"));
		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.printer.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_J, category));
		ClientTickEvents.END_CLIENT_TICK.register(Printer::tick);
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(literal("printer")
				.executes(ctx -> {
					ctx.getSource().sendFeedback(Text.literal("Printer is " + (enabled ? "ON" : "OFF") + String.format(java.util.Locale.ROOT,
							": %.1f blocks/s, reach %.1f, walking %s. /printer on | off | walk on|off | speed <blocks/s> | range <blocks>", perSecond, range, walk ? "on" : "off")).formatted(Formatting.GOLD));
					return 1;
				})
				.then(literal("on").executes(ctx -> setEnabled(true)))
				.then(literal("layers")
						.executes(ctx -> {
							ctx.getSource().sendFeedback(Text.literal(layerMin == Integer.MIN_VALUE ? "Printer builds every layer"
									: "Printer builds Y " + layerMin + " to " + layerMax).formatted(Formatting.GOLD));
							return 1;
						})
						.then(literal("all").executes(ctx -> {
							layerMin = Integer.MIN_VALUE;
							layerMax = Integer.MAX_VALUE;
							layerStep = 0;
							ctx.getSource().sendFeedback(Text.literal("Printer builds every layer").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(literal("here").executes(ctx -> {
							int y = MinecraftClient.getInstance().player.getBlockPos().getY();
							layerMin = y;
							layerMax = y;
							layerStep = 0;
							ctx.getSource().sendFeedback(Text.literal("Printer builds only Y " + y + " (the level your feet are at)").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(argument("from", IntegerArgumentType.integer(-64, 320))
								.executes(ctx -> {
									layerMin = layerMax = IntegerArgumentType.getInteger(ctx, "from");
									layerStep = 0;
									ctx.getSource().sendFeedback(Text.literal("Printer builds only Y " + layerMin).formatted(Formatting.GREEN));
									return 1;
								})
								.then(argument("to", IntegerArgumentType.integer(-64, 320)).executes(ctx -> {
									int a = IntegerArgumentType.getInteger(ctx, "from"), b = IntegerArgumentType.getInteger(ctx, "to");
									layerMin = Math.min(a, b);
									layerMax = Math.max(a, b);
									layerStep = 0;
									ctx.getSource().sendFeedback(Text.literal("Printer builds Y " + layerMin + " to " + layerMax).formatted(Formatting.GREEN));
									return 1;
								})
										// "layers 76 100 step 2": 76-77, then 78-79 once those are done, ... up to 100
										.then(literal("step").then(argument("size", IntegerArgumentType.integer(1, 64)).executes(ctx -> {
											int a = IntegerArgumentType.getInteger(ctx, "from"), b = IntegerArgumentType.getInteger(ctx, "to");
											layerStep = IntegerArgumentType.getInteger(ctx, "size");
											layerEnd = Math.max(a, b);
											layerMin = Math.min(a, b);
											layerMax = Math.min(layerMin + layerStep - 1, layerEnd);
											layerEmptyChecks = 0;
											ctx.getSource().sendFeedback(Text.literal("Printer builds Y " + layerMin + " to " + layerMax + " first, then moves up "
													+ layerStep + " at a time until Y " + layerEnd + " is done").formatted(Formatting.GREEN));
											return 1;
										})))))
						.then(literal("next").executes(ctx -> shiftLayers(ctx.getSource(), 1)))
						.then(literal("back").executes(ctx -> shiftLayers(ctx.getSource(), -1))))
				.then(literal("sneak")
						.then(literal("on").executes(ctx -> {
							sneak = true;
							ctx.getSource().sendFeedback(Text.literal("Printer holds shift when placing against chests, repeaters, doors, ...").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(literal("off").executes(ctx -> {
							sneak = false;
							ctx.getSource().sendFeedback(Text.literal("Printer won't hold shift").formatted(Formatting.YELLOW));
							return 1;
						})))
				.then(literal("walk")
						.then(literal("on").executes(ctx -> {
							walk = true;
							ctx.getSource().sendFeedback(Text.literal("Printer will walk to the rest of the build").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(literal("off").executes(ctx -> {
							walk = false;
							stopWalking(MinecraftClient.getInstance());
							ctx.getSource().sendFeedback(Text.literal("Printer stays where you are").formatted(Formatting.YELLOW));
							return 1;
						})))
				.then(literal("off").executes(ctx -> setEnabled(false)))
				.then(literal("fix")
						.then(literal("on").executes(ctx -> {
							fix = true;
							breakCounts.clear();
							ctx.getSource().sendFeedback(Text.literal("Printer breaks wrong blocks (best axe / pickaxe / shovel you have) and places the right ones").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(literal("off").executes(ctx -> {
							fix = false;
							stopBreaking(MinecraftClient.getInstance());
							ctx.getSource().sendFeedback(Text.literal("Printer won't break anything").formatted(Formatting.YELLOW));
							return 1;
						})))
				.then(literal("strict")
						.then(literal("on").executes(ctx -> {
							strict = true;
							ctx.getSource().sendFeedback(Text.literal("Printer only places on faces it can see, like a player").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(literal("off").executes(ctx -> {
							strict = false;
							ctx.getSource().sendFeedback(Text.literal("Printer may also place on faces it can't see (only works on servers without anti-cheat)").formatted(Formatting.YELLOW));
							return 1;
						})))
				.then(literal("speed").then(argument("perSecond", DoubleArgumentType.doubleArg(0.5, 20)).executes(ctx -> {
					perSecond = DoubleArgumentType.getDouble(ctx, "perSecond");
					ctx.getSource().sendFeedback(Text.literal("Printer speed: " + perSecond + " blocks/s").formatted(Formatting.GREEN));
					return 1;
				})))
				.then(literal("range").then(argument("blocks", DoubleArgumentType.doubleArg(1, 6)).executes(ctx -> {
					range = DoubleArgumentType.getDouble(ctx, "blocks");
					ctx.getSource().sendFeedback(Text.literal("Printer reach: " + range + " blocks").formatted(Formatting.GREEN));
					return 1;
				})))
				.then(literal("slot").then(argument("hotbarSlot", IntegerArgumentType.integer(1, 9)).executes(ctx -> {
					swapSlot = IntegerArgumentType.getInteger(ctx, "hotbarSlot") - 1;
					ctx.getSource().sendFeedback(Text.literal("Items from the inventory go into hotbar slot " + (swapSlot + 1)).formatted(Formatting.GREEN));
					return 1;
				})))));
	}

	private static int setEnabled(boolean on) {
		enabled = on;
		MinecraftClient client = MinecraftClient.getInstance();
		if (!on) {
			stopWalking(client);
			stopBreaking(client);
			walkTarget = null;
			walkPath.clear();
		} else {
			skipUntil.clear();
			breakCounts.clear();
			placeFails.clear();
		}
		if (client.player != null) {
			client.player.sendMessage(Text.literal("Printer " + (on ? "ON" : "OFF")).formatted(on ? Formatting.GREEN : Formatting.RED), true);
			if (on && schematicWorld() == null) {
				client.player.sendMessage(Text.literal("Printer: no Litematica schematic found. Load and place one in Litematica first.")
						.formatted(Formatting.YELLOW), false);
			}
		}
		return 1;
	}

	/** Litematica's world of placed schematics, or null if Litematica isn't installed / nothing is placed. */
	private static World schematicWorld() {
		try {
			Object w = Class.forName("fi.dy.masa.litematica.world.SchematicWorldHandler").getMethod("getSchematicWorld").invoke(null);
			return w instanceof World world ? world : null;
		} catch (Throwable t) {
			return null;
		}
	}

	private static void tick(MinecraftClient client) {
		while (toggleKey.wasPressed()) {
			setEnabled(!enabled);
		}
		if (sneakHold > 0 && --sneakHold == 0) {
			client.options.sneakKey.setPressed(false);
		}
		if (closeInventoryIn >= 0 && --closeInventoryIn < 0 && client.player != null && client.currentScreen instanceof InventoryScreen) {
			client.player.closeHandledScreen();
		}
		if (!enabled || client.player == null || client.world == null || client.interactionManager == null) {
			return;
		}
		if (client.currentScreen != null) {
			if (walk) {
				stopWalking(client);
			}
			stopBreaking(client);
			return; // never place while a menu is open
		}
		World schem = schematicWorld();
		if (schem == null) {
			return;
		}
		if (pending != null) {
			finishPending(client);
			return;
		}
		if (verifyPos != null && System.nanoTime() - verifyAt > 600_000_000L) {
			if (client.world.getBlockState(verifyPos).getBlock() != verifyBlock) {
				// the server didn't take it (out of reach for it, or something in the way): rest that spot after 2 misses
				if (placeFails.merge(verifyPos, 1, Integer::sum) >= 2) {
					skipUntil.put(verifyPos, System.nanoTime() + 30_000_000_000L);
					placeFails.remove(verifyPos);
				}
			} else {
				placeFails.remove(verifyPos);
			}
			verifyPos = null;
		}
		if (breakPos != null) {
			tickBreak(client, schem);
			return;
		}
		budget = Math.min(budget + perSecond / 20.0, 2);
		if (budget >= 1 && fix && startBreak(client, schem)) {
			budget -= 1;
			return;
		}
		if (budget >= 1 && (fixSettings(client, schem) || placeOne(client, schem))) {
			budget -= 1;
		}
		if (walk) {
			walkTick(client, schem);
		}
		layerStepTick(client, schem);
	}

	/** A missing block of the schematic. */
	private record Missing(BlockPos pos, BlockState want, double dist) {
	}

	/** Missing blocks around you (within {@code radius}), lowest first, then nearest. */
	private static java.util.List<Missing> findMissing(MinecraftClient client, World schem, double radius, int below, int above) {
		ClientPlayerEntity p = client.player;
		Vec3d eye = p.getEyePos();
		int r = (int) Math.ceil(radius);
		BlockPos feet = p.getBlockPos();
		java.util.List<Missing> out = new java.util.ArrayList<>();
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int dx = -r; dx <= r; dx++) {
			for (int dz = -r; dz <= r; dz++) {
				for (int dy = -below; dy <= above; dy++) {
					m.set(feet.getX() + dx, feet.getY() + dy, feet.getZ() + dz);
					double d = eye.squaredDistanceTo(Vec3d.ofCenter(m));
					if (d > radius * radius) {
						continue;
					}
					if (!inLayers(m)) {
						continue;
					}
					BlockState want = schem.getBlockState(m);
					if (want.isAir() || !(want.getBlock().asItem() instanceof BlockItem)) {
						continue;
					}
					BlockState have = client.world.getBlockState(m);
					if (have == want || !(have.isReplaceable() || isHalfSlabToDouble(have, want))) {
						continue; // already right, or something else is in the way (don't break things)
					}
					out.add(new Missing(m.toImmutable(), want, Math.sqrt(d)));
				}
			}
		}
		out.sort(java.util.Comparator.comparingInt((Missing x) -> x.pos().getY()).thenComparingDouble(Missing::dist));
		return out;
	}

	private static boolean hasItem(ClientPlayerEntity p, Item item) {
		var inv = p.getInventory();
		for (int i = 0; i < 36; i++) {
			if (inv.getStack(i).isOf(item)) {
				return true;
			}
		}
		return false;
	}

	/** Places one missing block within reach (lowest first, so walls go up from the bottom). True if placed. */
	private static boolean placeOne(MinecraftClient client, World schem) {
		ClientPlayerEntity p = client.player;
		int tries = 0;
		for (Missing miss : findMissing(client, schem, range, (int) Math.ceil(range) + 2, (int) Math.ceil(range) + 2)) {
			BlockPos pos = miss.pos();
			Long rest = skipUntil.get(pos);
			if (rest != null && rest > System.nanoTime()) {
				continue; // tried and failed recently
			}
			if (p.getBoundingBox().intersects(new net.minecraft.util.math.Box(pos)) && !isHalfSlabToDouble(client.world.getBlockState(pos), miss.want())) {
				continue; // would place it inside yourself
			}
			Item item = miss.want().getBlock().asItem();
			if (!hasItem(p, item) || !hasSupport(client, pos, miss.want())) {
				continue;
			}
			if (++tries > 12) {
				break;
			}
			if (!holdItem(client, item)) {
				return false; // switching items this tick
			}
			Placement how = findPlacement(client, pos, miss.want());
			if (how == null) {
				continue;
			}
			if (!escapes(client, schem, p.getBlockPos(), pos)) {
				continue; // that would wall you in: place it later from outside
			}
			if (sneak && interactive(client.world.getBlockState(how.hit.getBlockPos()))) {
				// clicking this block would open/toggle it: hold sneak (shift) so it places instead
				client.options.sneakKey.setPressed(true);
				sneakHold = 8;
				if (!p.isSneaking()) {
					return false; // let the server see the sneak first, place next tick
				}
			}
			// turn to face the right way now; the click happens next tick, after the game has sent the
			// new direction to the server the normal way (so the server places it facing the same way)
			verifyWant = miss.want().getBlock();
			pending = new Pending(how, pos, p.getYaw(), p.getPitch());
			p.setYaw(how.yaw);
			p.setPitch(how.pitch);
			p.setHeadYaw(how.yaw);
			lastPlacedAt = System.nanoTime();
			return true;
		}
		return false;
	}

	/** Something solid next to it to click on (or a half slab to turn into a double one). */
	private static boolean hasSupport(MinecraftClient client, BlockPos pos, BlockState want) {
		if (isHalfSlabToDouble(client.world.getBlockState(pos), want)) {
			return true;
		}
		for (Direction d : Direction.values()) {
			BlockState ns = client.world.getBlockState(pos.offset(d));
			if (!ns.isReplaceable() && !ns.isAir()) {
				return true;
			}
		}
		return false;
	}

	// ---------------------------------------------------------------- walking to the rest of the build

	/** A placement waiting for the server to see the new facing (done on the next tick). */
	private record Pending(Placement how, BlockPos pos, float backYaw, float backPitch) {
	}

	private static Pending pending;
	private static Block verifyWant;

	private static void finishPending(MinecraftClient client) {
		Pending pd = pending;
		pending = null;
		ClientPlayerEntity p = client.player;
		p.setYaw(pd.how.yaw);
		p.setPitch(pd.how.pitch);
		client.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(pd.how.yaw, pd.how.pitch, p.isOnGround(), p.horizontalCollision));
		client.interactionManager.interactBlock(p, Hand.MAIN_HAND, pd.how.hit);
		p.swingHand(Hand.MAIN_HAND);
		verifyPos = pd.pos;
		verifyBlock = verifyWant;
		verifyAt = System.nanoTime();
		p.setYaw(pd.backYaw);
		p.setPitch(pd.backPitch);
		p.setHeadYaw(pd.backYaw);
	}

	/**
	 * Settings you change by right-clicking a placed block (repeater delay, comparator mode, note,
	 * daylight sensor): click it until it matches the schematic. True if it clicked something.
	 */
	private static boolean fixSettings(MinecraftClient client, World schem) {
		ClientPlayerEntity p = client.player;
		Vec3d eye = p.getEyePos();
		int r = (int) Math.ceil(range);
		BlockPos center = BlockPos.ofFloored(eye);
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int dx = -r; dx <= r; dx++) {
			for (int dy = -r; dy <= r; dy++) {
				for (int dz = -r; dz <= r; dz++) {
					m.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
					if (eye.squaredDistanceTo(Vec3d.ofCenter(m)) > range * range) {
						continue;
					}
					if (!inLayers(m)) {
						continue;
					}
					BlockState have = client.world.getBlockState(m);
					BlockState want = schem.getBlockState(m);
					if (have.getBlock() != want.getBlock() || have == want) {
						continue;
					}
					boolean differs = false;
					for (String name : new String[] {"delay", "mode", "note", "inverted"}) {
						for (Property<?> prop : want.getProperties()) {
							if (prop.getName().equals(name) && have.contains(prop) && !have.get(prop).equals(want.get(prop))) {
								differs = true;
							}
						}
					}
					if (!differs) {
						continue;
					}
					if (client.options.sneakKey.isPressed() || p.isSneaking()) {
						client.options.sneakKey.setPressed(false); // sneaking would place instead of clicking it
						sneakHold = 0;
						return true;
					}
					BlockPos pos = m.toImmutable();
					client.interactionManager.interactBlock(p, Hand.MAIN_HAND,
							new BlockHitResult(Vec3d.ofCenter(pos).add(0, 0.4, 0), Direction.UP, pos, false));
					p.swingHand(Hand.MAIN_HAND);
					return true;
				}
			}
		}
		return false;
	}

	/** Only build these Y levels (inclusive); MIN/MAX_VALUE = everything. */
	private static int layerMin = Integer.MIN_VALUE, layerMax = Integer.MAX_VALUE;

	/** Building in batches: how many layers at a time (0 = off) and the top layer to stop after. */
	private static int layerStep, layerEnd, layerEmptyChecks, layerCheckTicks;

	/** Moves the layer range up (1) or down (-1) by its own height. */
	private static int shiftLayers(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource src, int dir) {
		if (layerMin == Integer.MIN_VALUE) {
			src.sendError(Text.literal("Pick some layers first, e.g. /printer layers 76 77"));
			return 0;
		}
		int h = layerMax - layerMin + 1;
		layerMin += dir * h;
		layerMax += dir * h;
		layerEmptyChecks = 0;
		src.sendFeedback(Text.literal("Printer builds Y " + layerMin + " to " + layerMax).formatted(Formatting.GREEN));
		return 1;
	}

	/** True if a block of the current layers near you (40 blocks sideways) still needs placing. */
	private static boolean layersHaveMissing(MinecraftClient client, World schem) {
		BlockPos feet = client.player.getBlockPos();
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int y = layerMin; y <= layerMax; y++) {
			for (int dx = -40; dx <= 40; dx++) {
				for (int dz = -40; dz <= 40; dz++) {
					m.set(feet.getX() + dx, y, feet.getZ() + dz);
					BlockState want = schem.getBlockState(m);
					if (want.isAir() || !(want.getBlock().asItem() instanceof BlockItem)) {
						continue;
					}
					BlockState have = client.world.getBlockState(m);
					if (have != want && (have.isReplaceable() || isHalfSlabToDouble(have, want))) {
						return true;
					}
					if (fix && wrongToFix(client, schem, m)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/** Batches: once the current layers are finished, move up to the next ones. */
	private static void layerStepTick(MinecraftClient client, World schem) {
		if (layerStep <= 0 || ++layerCheckTicks < 40) {
			return;
		}
		layerCheckTicks = 0;
		if (layersHaveMissing(client, schem)) {
			layerEmptyChecks = 0;
			return;
		}
		if (++layerEmptyChecks < 2) {
			return; // make sure (the last blocks may still be on their way to the server)
		}
		layerEmptyChecks = 0;
		int done = layerMax;
		if (layerMax >= layerEnd) {
			layerStep = 0;
			client.player.sendMessage(Text.literal("Printer: finished every layer up to Y " + done).formatted(Formatting.GREEN), false);
			setEnabled(false);
			return;
		}
		layerMin = layerMax + 1;
		layerMax = Math.min(layerMin + layerStep - 1, layerEnd);
		client.player.sendMessage(Text.literal("Printer: Y " + (layerMin - layerStep) + "-" + done + " done, now building Y " + layerMin + " to " + layerMax)
				.formatted(Formatting.GREEN), false);
	}

	private static boolean inLayers(BlockPos p) {
		return p.getY() >= layerMin && p.getY() <= layerMax;
	}

	private static boolean walk;
	/** Hold sneak when clicking blocks that would otherwise open or toggle (chests, repeaters, ...). */
	private static boolean sneak = true;
	private static int sneakHold;

	/** Blocks that do something when right-clicked, so placing against them needs sneak. */
	private static boolean interactive(BlockState state) {
		Block b = state.getBlock();
		return b instanceof net.minecraft.block.BlockWithEntity // chests, furnaces, hoppers, barrels, signs, beds, ...
				|| b instanceof net.minecraft.block.AbstractRedstoneGateBlock // repeaters, comparators
				|| b instanceof net.minecraft.block.DoorBlock || b instanceof net.minecraft.block.TrapdoorBlock
				|| b instanceof net.minecraft.block.FenceGateBlock || b instanceof net.minecraft.block.ButtonBlock
				|| b instanceof net.minecraft.block.LeverBlock || b instanceof net.minecraft.block.NoteBlock
				|| b instanceof net.minecraft.block.CraftingTableBlock || b instanceof net.minecraft.block.AnvilBlock
				|| b instanceof net.minecraft.block.StonecutterBlock || b instanceof net.minecraft.block.GrindstoneBlock
				|| b instanceof net.minecraft.block.LoomBlock || b instanceof net.minecraft.block.CartographyTableBlock
				|| b instanceof net.minecraft.block.SmithingTableBlock || b instanceof net.minecraft.block.CakeBlock
				|| b instanceof net.minecraft.block.ComposterBlock || b instanceof net.minecraft.block.RedstoneWireBlock
				|| b instanceof net.minecraft.block.DaylightDetectorBlock || b instanceof net.minecraft.block.RespawnAnchorBlock;
	}
	private static long lastPlacedAt;
	private static BlockPos walkTarget;
	private static long walkSince, walkBestAt;
	private static double walkBest;
	private static final java.util.Map<BlockPos, Long> skipUntil = new java.util.HashMap<>();
	private static int walkScanTicks;
	private static final java.util.List<Vec3d> walkPath = new java.util.ArrayList<>();
	private static int walkIdx, walkRepaths;
	private static long reachSince;
	/** The walk target is a wrong block to break (not one to place). */
	private static boolean walkTargetBreak;
	/** Only place the way a real player could (a face you can see, looking at it). */
	private static boolean strict = true;
	/** The last placement, checked a moment later: if it didn't appear, that spot is given a rest. */
	private static BlockPos verifyPos;
	private static Block verifyBlock;
	private static long verifyAt;
	private static final java.util.Map<BlockPos, Integer> placeFails = new java.util.HashMap<>();
	private static long lastMessageAt;

	private static void setWalkKeys(MinecraftClient client, boolean forward, boolean jump) {
		client.options.forwardKey.setPressed(forward);
		client.options.jumpKey.setPressed(jump);
	}

	/**
	 * When nothing is left within reach, walk to a spot from which the nearest placeable block (or a
	 * wrong block to break) is in reach. Walks a path on the level you're on: never jumps, never
	 * climbs onto walls, never steps off an edge and never stands where a block still has to go.
	 */
	private static void walkTick(MinecraftClient client, World schem) {
		ClientPlayerEntity p = client.player;
		long now = System.nanoTime();
		if (now - lastPlacedAt < 600_000_000L || breakPos != null) {
			stopWalking(client); // still working here
			reachSince = 0;
			return;
		}
		if (walkTarget == null || ++walkScanTicks >= 20) {
			walkScanTicks = 0;
			BlockPos old = walkTarget;
			walkTarget = null;
			int feetY = p.getBlockPos().getY();
			for (Missing miss : findMissing(client, schem, 32, 3, 5)) {
				Long skip = skipUntil.get(miss.pos());
				if (skip != null && skip > now) {
					continue;
				}
				int dy = miss.pos().getY() - feetY;
				if (dy > 3 || dy < -2 || !hasItem(p, miss.want().getBlock().asItem()) || !hasSupport(client, miss.pos(), miss.want())) {
					continue; // out of reach upwards/downwards, no item, or nothing to place it against yet
				}
				walkTarget = miss.pos();
				walkTargetBreak = false;
				break;
			}
			if (walkTarget == null && fix) {
				walkTarget = nearestWrong(client, schem, 32, now);
				walkTargetBreak = true;
			}
			if (walkTarget == null) {
				stopWalking(client);
				walkPath.clear();
				if (now - lastMessageAt > 10_000_000_000L) {
					lastMessageAt = now;
					p.sendMessage(Text.literal("Printer: nothing left I can reach from the ground (done, out of blocks, or blocks too high)")
							.formatted(Formatting.YELLOW), true);
				}
				return;
			}
			if (!walkTarget.equals(old)) {
				walkSince = now;
				walkBest = Double.MAX_VALUE;
				walkBestAt = now;
				walkRepaths = 0;
				reachSince = 0;
				if (!makeWalkPath(client, schem, walkTarget)) {
					giveUpTarget(client, now);
					return;
				}
			}
		}
		Vec3d target = Vec3d.ofCenter(walkTarget);
		boolean inReach = p.getEyePos().distanceTo(target) <= range - 0.7;
		if (inReach && walkIdx < walkPath.size()) {
			// close enough already? only stop early if it can really be done from here (and won't wall you in)
			inReach = workableFrom(client, schem, walkTarget, p.getEyePos())
					&& (walkTargetBreak || escapes(client, schem, p.getBlockPos(), walkTarget));
		}
		if (inReach) {
			stopWalking(client); // in reach: the placer / breaker takes over
			if (reachSince == 0) {
				reachSince = now;
			} else if (now - reachSince > 2_500_000_000L && lastPlacedAt < reachSince) {
				giveUpTarget(client, now); // in reach but it can't be placed from here (no face it can see)
			}
			return;
		}
		reachSince = 0;
		if (walkIdx >= walkPath.size()) {
			if (!makeWalkPath(client, schem, walkTarget)) {
				giveUpTarget(client, now);
			}
			return;
		}
		Vec3d wp = walkPath.get(walkIdx);
		double dx = wp.x - p.getX(), dz = wp.z - p.getZ();
		double d = Math.sqrt(dx * dx + dz * dz);
		if (d < walkBest - 0.1) {
			walkBest = d;
			walkBestAt = now;
		}
		if (d < (walkIdx == walkPath.size() - 1 ? 0.3 : 0.45)) {
			walkIdx++;
			walkBest = Double.MAX_VALUE;
			walkBestAt = now;
			if (walkIdx >= walkPath.size()) {
				stopWalking(client);
			}
			return;
		}
		if (now - walkBestAt > 3_000_000_000L || now - walkSince > 60_000_000_000L) {
			if (++walkRepaths <= 1 && now - walkSince < 60_000_000_000L && makeWalkPath(client, schem, walkTarget)) {
				walkBestAt = now;
				return;
			}
			giveUpTarget(client, now);
			return;
		}
		float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
		p.setYaw(yaw);
		p.setHeadYaw(yaw);
		// slow down for the last waypoint so you don't slide past it
		boolean go = walkIdx < walkPath.size() - 1 || d > 0.6 || p.getVelocity().horizontalLength() < 0.08;
		setWalkKeys(client, go, false);
	}

	private static void giveUpTarget(MinecraftClient client, long now) {
		skipUntil.put(walkTarget, now + 30_000_000_000L); // can't get there / place it: try others for a while
		walkTarget = null;
		walkPath.clear();
		reachSince = 0;
		stopWalking(client);
	}

	/** Somewhere you can stand: room for your body, solid ground, and not where the schematic still wants a block. */
	private static boolean standable(MinecraftClient client, World schem, BlockPos feet) {
		World w = client.world;
		BlockPos head = feet.up(), below = feet.down();
		if (!w.getBlockState(feet).getCollisionShape(w, feet).isEmpty() || !w.getBlockState(head).getCollisionShape(w, head).isEmpty()
				|| !w.getFluidState(feet).isEmpty()) {
			return false;
		}
		BlockState under = w.getBlockState(below);
		if (under.getCollisionShape(w, below).isEmpty() || !w.getFluidState(below).isEmpty()
				|| under.getBlock() instanceof net.minecraft.block.FenceBlock || under.getBlock() instanceof net.minecraft.block.WallBlock) {
			return false;
		}
		return true;
	}

	/** The schematic wants a block where your feet or head would be (fine to walk through, not to stop in). */
	private static boolean buildSpot(World schem, BlockPos feet) {
		return !schem.getBlockState(feet).isAir() || !schem.getBlockState(feet.up()).isAir();
	}

	/**
	 * With {@code solid} filled in, can you still walk away from {@code start} (24 blocks out on your
	 * level)? False means that block would wall you in.
	 */
	private static boolean escapes(MinecraftClient client, World schem, BlockPos start, BlockPos solid) {
		int y = start.getY();
		if (solid.getY() != y && solid.getY() != y + 1) {
			return true; // a floor or a block above your head can't trap you
		}
		int R = 24, size = 2 * R + 1;
		int x0 = start.getX() - R, z0 = start.getZ() - R;
		byte[] ok = new byte[size * size];
		java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
		int st = R * size + R;
		ok[st] = 3; // visited
		q.add(st);
		BlockPos.Mutable m = new BlockPos.Mutable();
		int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		int visits = 0;
		while (!q.isEmpty() && visits++ < 3000) {
			int c = q.poll();
			int ci = c / size, ck = c % size;
			if (ci == 0 || ck == 0 || ci == size - 1 || ck == size - 1) {
				return true;
			}
			for (int[] d : dirs) {
				int ni = ci + d[0], nk = ck + d[1], n = ni * size + nk;
				if (ok[n] != 0) {
					continue;
				}
				int wx = x0 + ni, wz = z0 + nk;
				boolean free = !(wx == solid.getX() && wz == solid.getZ()) && standable(client, schem, m.set(wx, y, wz).toImmutable());
				ok[n] = free ? (byte) 3 : (byte) 2;
				if (free) {
					q.add(n);
				}
			}
		}
		return visits >= 3000; // a big open area counts as out
	}

	/** Could the target be placed (or broken) with your eyes at {@code eye}? */
	private static boolean workableFrom(MinecraftClient client, World schem, BlockPos target, Vec3d eye) {
		if (walkTargetBreak) {
			return visibleFace(client, target, eye) != null;
		}
		return findPlacement(client, target, schem.getBlockState(target), eye, true) != null;
	}

	/**
	 * Shortest flat path (8 directions, no corner cutting) to the nearest spot from which
	 * {@code target} is within reach. False if there's no such spot near you.
	 */
	private static boolean makeWalkPath(MinecraftClient client, World schem, BlockPos target) {
		ClientPlayerEntity p = client.player;
		walkPath.clear();
		walkIdx = 0;
		int R = 34, size = 2 * R + 1;
		BlockPos feet = p.getBlockPos();
		int x0 = feet.getX() - R, z0 = feet.getZ() - R, y = feet.getY();
		byte[] ok = new byte[size * size]; // 0 unknown, 1 ok, 2 blocked
		double[] dist = new double[size * size];
		int[] prev = new int[size * size];
		java.util.Arrays.fill(dist, Double.MAX_VALUE);
		int start = R * size + R;
		dist[start] = 0;
		prev[start] = -1;
		ok[start] = 1;
		Vec3d tc = Vec3d.ofCenter(target);
		double reach = range - 0.8;
		java.util.PriorityQueue<double[]> q = new java.util.PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
		q.add(new double[] {0, start});
		int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
		BlockPos.Mutable m = new BlockPos.Mutable();
		int goal = -1, pops = 0, goalTests = 0, escapeTests = 0;
		while (!q.isEmpty() && pops++ < 20000) {
			double[] cur = q.poll();
			int c = (int) cur[1];
			if (cur[0] > dist[c]) {
				continue;
			}
			int ci = c / size, ck = c % size;
			double ex = x0 + ci + 0.5, ez = z0 + ck + 0.5;
			if (tc.squaredDistanceTo(ex, y + 1.62, ez) <= reach * reach && goalTests < 80
					&& !new net.minecraft.util.math.Box(x0 + ci + 0.2, y, z0 + ck + 0.2, x0 + ci + 0.8, y + 1.8, z0 + ck + 0.8).intersects(new net.minecraft.util.math.Box(target))) {
				BlockPos here = new BlockPos(x0 + ci, y, z0 + ck);
				if (!buildSpot(schem, here)) {
					goalTests++;
					// only a spot it can really place (or break) it from, and that it can still walk away from afterwards
					if (workableFrom(client, schem, target, new Vec3d(ex, y + 1.62, ez))
							&& (walkTargetBreak || escapeTests++ >= 15 || escapes(client, schem, here, target))) {
						goal = c;
						break;
					}
				}
			}
			for (int[] d : dirs) {
				int ni = ci + d[0], nk = ck + d[1];
				if (ni < 0 || nk < 0 || ni >= size || nk >= size) {
					continue;
				}
				if (!cellOk(client, schem, ok, m, x0, y, z0, size, ni, nk)) {
					continue;
				}
				if (d[0] != 0 && d[1] != 0 && (!cellOk(client, schem, ok, m, x0, y, z0, size, ni, ck) || !cellOk(client, schem, ok, m, x0, y, z0, size, ci, nk))) {
					continue; // don't cut corners
				}
				int n = ni * size + nk;
				double nd = dist[c] + (d[0] != 0 && d[1] != 0 ? 1.4142 : 1.0)
						+ (buildSpot(schem, m.set(x0 + ni, y, z0 + nk)) ? 3 : 0); // avoid walking through the build
				if (nd < dist[n] - 1e-9) {
					dist[n] = nd;
					prev[n] = c;
					q.add(new double[] {nd, n});
				}
			}
		}
		if (goal < 0) {
			return false;
		}
		java.util.ArrayDeque<Vec3d> rev = new java.util.ArrayDeque<>();
		for (int c = goal; c >= 0 && c != start; c = prev[c]) {
			rev.addFirst(new Vec3d(x0 + c / size + 0.5, y, z0 + c % size + 0.5));
		}
		walkPath.addAll(rev);
		return true;
	}

	private static boolean cellOk(MinecraftClient client, World schem, byte[] ok, BlockPos.Mutable m, int x0, int y, int z0, int size, int i, int k) {
		int idx = i * size + k;
		if (ok[idx] == 0) {
			ok[idx] = standable(client, schem, m.set(x0 + i, y, z0 + k).toImmutable()) ? (byte) 1 : (byte) 2;
		}
		return ok[idx] == 1;
	}

	// ---------------------------------------------------------------- fixing mistakes: break wrong blocks

	/** Break blocks that don't match the schematic (with the best axe / pickaxe / shovel you have). */
	private static boolean fix = true;
	private static BlockPos breakPos;
	private static Direction breakSide;
	private static Vec3d breakAim;
	private static int breakTicks;
	private static boolean breakStarted;
	private static final java.util.Map<BlockPos, Integer> breakCounts = new java.util.HashMap<>();

	/** A block is there, but not the one (or not facing the way) the schematic wants. */
	private static boolean isWrong(BlockState have, BlockState want) {
		if (want.isAir() || have.isAir() || have.isReplaceable() || !(want.getBlock().asItem() instanceof BlockItem)) {
			return false;
		}
		if (have.getBlock() instanceof net.minecraft.block.FluidBlock) {
			return false;
		}
		if (have.getBlock() != want.getBlock()) {
			return true;
		}
		return !placementMatches(have, want) && !isHalfSlabToDouble(have, want);
	}

	private static boolean wrongToFix(MinecraftClient client, World schem, BlockPos pos) {
		if (!inLayers(pos) || breakCounts.getOrDefault(pos, 0) >= 3) {
			return false;
		}
		BlockState have = client.world.getBlockState(pos);
		return isWrong(have, schem.getBlockState(pos)) && have.getHardness(client.world, pos) >= 0;
	}

	private static BlockPos nearestWrong(MinecraftClient client, World schem, int radius, long now) {
		BlockPos feet = client.player.getBlockPos();
		BlockPos best = null;
		double bd = Double.MAX_VALUE;
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int dx = -radius; dx <= radius; dx++) {
			for (int dz = -radius; dz <= radius; dz++) {
				for (int dy = -2; dy <= 4; dy++) {
					m.set(feet.getX() + dx, feet.getY() + dy, feet.getZ() + dz);
					double d = dx * dx + dz * dz + dy * dy;
					if (d >= bd || !wrongToFix(client, schem, m)) {
						continue;
					}
					Long skip = skipUntil.get(m);
					if (skip != null && skip > now) {
						continue;
					}
					bd = d;
					best = m.toImmutable();
				}
			}
		}
		return best;
	}

	/** A point on a face of {@code pos} you can see from your eyes, and that face; null if none. */
	private static Object[] visibleFace(MinecraftClient client, BlockPos pos) {
		return visibleFace(client, pos, client.player.getEyePos());
	}

	private static Object[] visibleFace(MinecraftClient client, BlockPos pos, Vec3d eye) {
		ClientPlayerEntity p = client.player;
		double[] grid = {0.5, 0.25, 0.75};
		for (Direction face : Direction.values()) {
			Vec3d normal = new Vec3d(face.getOffsetX(), face.getOffsetY(), face.getOffsetZ());
			if (eye.subtract(Vec3d.ofCenter(pos).add(normal.multiply(0.5))).dotProduct(normal) <= 0) {
				continue;
			}
			for (double u : grid) {
				for (double v : grid) {
					Vec3d pt = facePoint(pos, face, u, v);
					if (eye.distanceTo(pt) > range) {
						continue;
					}
					BlockHitResult ray = client.world.raycast(new net.minecraft.world.RaycastContext(eye, pt.subtract(normal.multiply(0.05)),
							net.minecraft.world.RaycastContext.ShapeType.OUTLINE, net.minecraft.world.RaycastContext.FluidHandling.NONE, p));
					if (ray.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK && ray.getBlockPos().equals(pos)) {
						return new Object[] {ray.getPos(), ray.getSide()};
					}
				}
			}
		}
		return null;
	}

	/** Best tool in your inventory for this block (inventory index), or -1 if nothing beats your hand. */
	private static int bestTool(ClientPlayerEntity p, BlockState st) {
		var inv = p.getInventory();
		int best = -1;
		float bs = 1.0f;
		for (int i = 0; i < 36; i++) {
			ItemStack s = inv.getStack(i);
			if (s.isEmpty()) {
				continue;
			}
			float sp = s.getMiningSpeedMultiplier(st);
			if (sp > bs || (sp == bs && best >= 0 && i == inv.getSelectedSlot())) {
				bs = sp;
				best = i;
			}
		}
		return best;
	}

	/** Puts inventory slot {@code i} in your hand. True when it's already there. */
	private static boolean holdSlot(MinecraftClient client, int i) {
		ClientPlayerEntity p = client.player;
		if (i < 9) {
			if (p.getInventory().getSelectedSlot() != i) {
				KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(client.options.hotbarKeys[i].getBoundKeyTranslationKey()));
				return false;
			}
			return true;
		}
		client.setScreen(new InventoryScreen(p));
		client.interactionManager.clickSlot(p.playerScreenHandler.syncId, i, swapSlot, SlotActionType.SWAP, p);
		closeInventoryIn = 2;
		KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(client.options.hotbarKeys[swapSlot].getBoundKeyTranslationKey()));
		return false;
	}

	/** Finds a wrong block in reach, gets the right tool out and turns to it. True if busy with that. */
	private static boolean startBreak(MinecraftClient client, World schem) {
		ClientPlayerEntity p = client.player;
		Vec3d eye = p.getEyePos();
		int r = (int) Math.ceil(range);
		BlockPos center = BlockPos.ofFloored(eye);
		BlockPos.Mutable m = new BlockPos.Mutable();
		long now = System.nanoTime();
		for (int dy = r; dy >= -r; dy--) { // top first, so nothing is left hanging
			for (int dx = -r; dx <= r; dx++) {
				for (int dz = -r; dz <= r; dz++) {
					m.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
					if (eye.squaredDistanceTo(Vec3d.ofCenter(m)) > range * range || !wrongToFix(client, schem, m)) {
						continue;
					}
					Long skip = skipUntil.get(m);
					if (skip != null && skip > now) {
						continue;
					}
					BlockPos pos = m.toImmutable();
					Object[] face = visibleFace(client, pos);
					if (face == null) {
						continue;
					}
					int tool = bestTool(p, client.world.getBlockState(pos));
					if (tool >= 0 && !holdSlot(client, tool)) {
						return true; // getting the tool out; start next tick
					}
					breakPos = pos;
					breakAim = (Vec3d) face[0];
					breakSide = (Direction) face[1];
					breakTicks = 0;
					breakStarted = false;
					aimAt(p, breakAim); // start hitting next tick, once the server has the new direction
					return true;
				}
			}
		}
		return false;
	}

	private static void aimAt(ClientPlayerEntity p, Vec3d pt) {
		Vec3d to = pt.subtract(p.getEyePos());
		float yaw = (float) Math.toDegrees(Math.atan2(-to.x, to.z));
		float pitch = (float) -Math.toDegrees(Math.atan2(to.y, Math.sqrt(to.x * to.x + to.z * to.z)));
		p.setYaw(yaw);
		p.setHeadYaw(yaw);
		p.setPitch(pitch);
	}

	private static void tickBreak(MinecraftClient client, World schem) {
		ClientPlayerEntity p = client.player;
		BlockState have = client.world.getBlockState(breakPos);
		if (!isWrong(have, schem.getBlockState(breakPos))) {
			breakPos = null; // gone (or fixed): the placer puts the right one in
			lastPlacedAt = System.nanoTime();
			return;
		}
		if (++breakTicks > 300 || p.getEyePos().distanceTo(breakAim) > range + 0.5) {
			client.interactionManager.cancelBlockBreaking();
			breakCounts.merge(breakPos, 1, Integer::sum);
			skipUntil.put(breakPos, System.nanoTime() + 30_000_000_000L);
			breakPos = null;
			return;
		}
		aimAt(p, breakAim);
		if (!breakStarted) {
			client.interactionManager.attackBlock(breakPos, breakSide);
			breakStarted = true;
			breakCounts.merge(breakPos, 1, Integer::sum);
		} else {
			client.interactionManager.updateBlockBreakingProgress(breakPos, breakSide);
		}
		p.swingHand(Hand.MAIN_HAND);
		lastPlacedAt = System.nanoTime();
	}

	private static void stopBreaking(MinecraftClient client) {
		if (breakPos != null && client.interactionManager != null) {
			client.interactionManager.cancelBlockBreaking();
		}
		breakPos = null;
	}

	private static void stopWalking(MinecraftClient client) {
		setWalkKeys(client, false, false);
	}

	private static boolean isHalfSlabToDouble(BlockState have, BlockState want) {
		return have.getBlock() == want.getBlock() && have.contains(net.minecraft.state.property.Properties.SLAB_TYPE)
				&& want.get(net.minecraft.state.property.Properties.SLAB_TYPE) == net.minecraft.block.enums.SlabType.DOUBLE
				&& have.get(net.minecraft.state.property.Properties.SLAB_TYPE) != net.minecraft.block.enums.SlabType.DOUBLE;
	}

	/** Puts the item in your hand: hotbar first, otherwise swapped in from the inventory. */
	private static boolean holdItem(MinecraftClient client, Item item) {
		ClientPlayerEntity p = client.player;
		var inv = p.getInventory();
		for (int i = 0; i < 9; i++) {
			if (inv.getStack(i).isOf(item)) {
				if (inv.getSelectedSlot() != i) {
					KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(client.options.hotbarKeys[i].getBoundKeyTranslationKey()));
					return false; // switch this tick, place next tick
				}
				return true;
			}
		}
		for (int i = 9; i < 36; i++) {
			if (inv.getStack(i).isOf(item)) {
				// servers can ignore inventory clicks while it's closed: open it for a moment
				client.setScreen(new InventoryScreen(p));
				client.interactionManager.clickSlot(p.playerScreenHandler.syncId, i, swapSlot, SlotActionType.SWAP, p);
				closeInventoryIn = 2;
				KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(client.options.hotbarKeys[swapSlot].getBoundKeyTranslationKey()));
				return false;
			}
		}
		if (p.age % 100 == 0) {
			p.sendMessage(Text.literal("Printer: out of " + item.getName().getString()).formatted(Formatting.YELLOW), true);
		}
		return false;
	}

	private record Placement(BlockHitResult hit, float yaw, float pitch) {
	}

	/**
	 * Tries the ways of placing the block (which neighbour face to click, where on it, and which way to
	 * look) and returns the first one that would give the same facing/axis/half/... as the schematic.
	 */
	private static Placement findPlacement(MinecraftClient client, BlockPos pos, BlockState want) {
		return findPlacement(client, pos, want, client.player.getEyePos(), false);
	}

	/** With {@code simulate}: would it work with your eyes at {@code eyeAt} (only real-looking placements count)? */
	private static Placement findPlacement(MinecraftClient client, BlockPos pos, BlockState want, Vec3d eyeAt, boolean simulate) {
		ClientPlayerEntity p = client.player;
		Block block = want.getBlock();
		ItemStack stack = simulate ? new ItemStack(block.asItem()) : p.getMainHandStack();
		float oldYaw = p.getYaw(), oldPitch = p.getPitch();
		float[] yaws = {oldYaw, 0, 90, 180, -90};
		float[] pitches = {0, 60, -60, 89, -89};
		double[] yOffsets = {0.5, 0.9, 0.1};
		Placement found = null;
		try {
			// clicking an existing half slab to make it double
			if (isHalfSlabToDouble(client.world.getBlockState(pos), want)) {
				boolean bottom = client.world.getBlockState(pos).get(net.minecraft.state.property.Properties.SLAB_TYPE) == net.minecraft.block.enums.SlabType.BOTTOM;
				Direction side = bottom ? Direction.UP : Direction.DOWN;
				return new Placement(new BlockHitResult(Vec3d.ofCenter(pos).add(0, bottom ? 0.5 : -0.5, 0), side, pos, false), oldYaw, oldPitch);
			}
			// First choice: a placement that looks like a real one. Click a face you can actually see,
			// looking straight at the point you click (servers with anti-cheat reject anything else).
			Vec3d eye = eyeAt;
			double[] grid = {0.5, 0.25, 0.75, 0.1, 0.9};
			for (Direction d : Direction.values()) {
				BlockPos neighbor = pos.offset(d);
				BlockState ns = client.world.getBlockState(neighbor);
				if (ns.isReplaceable() || ns.isAir()) {
					continue;
				}
				Direction face = d.getOpposite();
				Vec3d normal = new Vec3d(face.getOffsetX(), face.getOffsetY(), face.getOffsetZ());
				Vec3d faceCenter = Vec3d.ofCenter(neighbor).add(normal.multiply(0.5));
				if (eye.subtract(faceCenter).dotProduct(normal) <= 0) {
					continue; // that face points away from you: you couldn't click it
				}
				for (double u : grid) {
					for (double v : grid) {
						Vec3d hitVec = facePoint(neighbor, face, u, v);
						if (eye.distanceTo(hitVec) > range) {
							continue;
						}
						// nothing in the way between your eyes and that point
						net.minecraft.util.hit.BlockHitResult ray = client.world.raycast(new net.minecraft.world.RaycastContext(eye,
								hitVec.subtract(normal.multiply(0.02)), net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
								net.minecraft.world.RaycastContext.FluidHandling.NONE, p));
						if (ray.getType() != net.minecraft.util.hit.HitResult.Type.BLOCK || !ray.getBlockPos().equals(neighbor) || ray.getSide() != face) {
							continue;
						}
						Vec3d to = hitVec.subtract(eye);
						float yaw = (float) Math.toDegrees(Math.atan2(-to.x, to.z));
						float pitch = (float) -Math.toDegrees(Math.atan2(to.y, Math.sqrt(to.x * to.x + to.z * to.z)));
						BlockHitResult hit = new BlockHitResult(ray.getPos(), face, neighbor, false);
						p.setYaw(yaw);
						p.setPitch(pitch);
						BlockState result = block.getPlacementState(new ItemPlacementContext(p, Hand.MAIN_HAND, stack, hit));
						if (result != null && placementMatches(result, want)) {
							return new Placement(hit, yaw, pitch);
						}
					}
				}
			}
			// Otherwise: any way that gives the right facing (works on servers that don't check where you look)
			for (Direction d : strict || simulate ? new Direction[0] : Direction.values()) {
				BlockPos neighbor = pos.offset(d);
				BlockState ns = client.world.getBlockState(neighbor);
				if (ns.isReplaceable() || ns.isAir()) {
					continue; // need something solid to click on
				}
				Direction face = d.getOpposite(); // the face of the neighbour that touches our spot
				for (double yo : yOffsets) {
					Vec3d hitVec = Vec3d.ofCenter(neighbor).add(face.getOffsetX() * 0.5, face.getOffsetY() * 0.5, face.getOffsetZ() * 0.5);
					if (face.getAxis() != Direction.Axis.Y) {
						hitVec = new Vec3d(hitVec.x, neighbor.getY() + yo, hitVec.z);
					}
					BlockHitResult hit = new BlockHitResult(hitVec, face, neighbor, false);
					if (p.getEyePos().distanceTo(hitVec) > range + 0.5) {
						continue;
					}
					for (float yaw : yaws) {
						for (float pitch : pitches) {
							p.setYaw(yaw);
							p.setPitch(pitch);
							BlockState result = block.getPlacementState(new ItemPlacementContext(p, Hand.MAIN_HAND, stack, hit));
							if (result != null && placementMatches(result, want)) {
								found = new Placement(hit, yaw, pitch);
								return found;
							}
						}
					}
				}
			}
		} catch (Throwable t) {
			return null;
		} finally {
			p.setYaw(oldYaw);
			p.setPitch(oldPitch);
		}
		return found;
	}

	/** A point on a block face: u and v (0-1) across the face. */
	private static Vec3d facePoint(BlockPos b, Direction face, double u, double v) {
		double x = b.getX(), y = b.getY(), z = b.getZ();
		return switch (face) {
			case UP -> new Vec3d(x + u, y + 1, z + v);
			case DOWN -> new Vec3d(x + u, y, z + v);
			case NORTH -> new Vec3d(x + u, y + v, z);
			case SOUTH -> new Vec3d(x + u, y + v, z + 1);
			case WEST -> new Vec3d(x, y + v, z + u);
			case EAST -> new Vec3d(x + 1, y + v, z + u);
		};
	}

	private static boolean placementMatches(BlockState result, BlockState want) {
		for (Property<?> prop : want.getProperties()) {
			if (PLACEMENT_PROPS.contains(prop.getName()) && result.contains(prop)
					&& !result.get(prop).equals(want.get(prop))) {
				return false;
			}
		}
		return true;
	}
}
