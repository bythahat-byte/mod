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
			walkTarget = null;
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
		budget = Math.min(budget + perSecond / 20.0, 2);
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

	private static void finishPending(MinecraftClient client) {
		Pending pd = pending;
		pending = null;
		ClientPlayerEntity p = client.player;
		p.setYaw(pd.how.yaw);
		p.setPitch(pd.how.pitch);
		client.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(pd.how.yaw, pd.how.pitch, p.isOnGround(), p.horizontalCollision));
		client.interactionManager.interactBlock(p, Hand.MAIN_HAND, pd.how.hit);
		p.swingHand(Hand.MAIN_HAND);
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
	private static long lastMessageAt;

	private static void setWalkKeys(MinecraftClient client, boolean forward, boolean jump) {
		client.options.forwardKey.setPressed(forward);
		client.options.jumpKey.setPressed(jump);
	}

	/**
	 * When nothing is left within reach, walk towards the nearest block that can be placed next
	 * (lowest first): face it, walk, hop up single steps, never off a drop of more than one block.
	 */
	private static void walkTick(MinecraftClient client, World schem) {
		ClientPlayerEntity p = client.player;
		long now = System.nanoTime();
		if (now - lastPlacedAt < 600_000_000L) {
			stopWalking(client); // still placing here
			return;
		}
		if (walkTarget == null || ++walkScanTicks >= 10) {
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
				break;
			}
			if (walkTarget == null) {
				stopWalking(client);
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
			}
		}
		Vec3d target = Vec3d.ofCenter(walkTarget);
		double dist = p.getEyePos().distanceTo(target);
		if (dist <= range - 0.7) {
			stopWalking(client); // in reach: the placer takes over
			return;
		}
		if (dist < walkBest - 0.2) {
			walkBest = dist;
			walkBestAt = now;
		}
		if (now - walkBestAt > 4_000_000_000L || now - walkSince > 40_000_000_000L) {
			skipUntil.put(walkTarget, now + 30_000_000_000L); // can't get there: try others for a while
			walkTarget = null;
			stopWalking(client);
			return;
		}
		double dx = target.x - p.getX(), dz = target.z - p.getZ();
		float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
		p.setYaw(yaw);
		p.setHeadYaw(yaw);
		// don't walk off a drop: the ground one step ahead and the block below it must not both be air
		Vec3d ahead = new Vec3d(p.getX() - Math.sin(Math.toRadians(yaw)) * 0.8, p.getY(), p.getZ() + Math.cos(Math.toRadians(yaw)) * 0.8);
		BlockPos aheadFeet = BlockPos.ofFloored(ahead);
		boolean drop = client.world.getBlockState(aheadFeet.down()).isAir() && client.world.getBlockState(aheadFeet.down(2)).isAir()
				&& client.world.getBlockState(aheadFeet).isAir();
		if (drop) {
			skipUntil.put(walkTarget, now + 30_000_000_000L);
			walkTarget = null;
			stopWalking(client);
			return;
		}
		setWalkKeys(client, true, p.horizontalCollision && p.isOnGround());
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
		ClientPlayerEntity p = client.player;
		Block block = want.getBlock();
		ItemStack stack = p.getMainHandStack();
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
			Vec3d eye = p.getEyePos();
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
			for (Direction d : Direction.values()) {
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
