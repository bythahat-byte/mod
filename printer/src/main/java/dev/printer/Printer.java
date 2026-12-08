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
	private static double perSecond = 12;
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
				.then(literal("why").executes(ctx -> why(ctx.getSource())))
				.then(literal("snow")
						.then(literal("ignore").executes(ctx -> {
							snowBreak = false;
							ctx.getSource().sendFeedback(Text.literal("Printer leaves snow layers alone (blocks go straight into one layer of snow)").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(literal("break").executes(ctx -> {
							snowBreak = true;
							ctx.getSource().sendFeedback(Text.literal("Printer shovels away snow layers on and next to the build").formatted(Formatting.GREEN));
							return 1;
						})))
				.then(literal("lean")
						.then(literal("on").executes(ctx -> {
							lean = true;
							ctx.getSource().sendFeedback(Text.literal("Printer sneaks to edges to reach faces it can't see from the middle of a block").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(literal("off").executes(ctx -> {
							lean = false;
							edgePos = null;
							ctx.getSource().sendFeedback(Text.literal("Printer won't lean over edges").formatted(Formatting.YELLOW));
							return 1;
						})))
				.then(literal("scaffold")
						.then(literal("on").executes(ctx -> {
							scaffold = true;
							ctx.getSource().sendFeedback(Text.literal("Printer puts down a temporary block (" + scaffoldId
									+ ") to place against when a block needs a face that isn't there, and breaks it after").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(literal("off").executes(ctx -> {
							scaffold = false;
							ctx.getSource().sendFeedback(Text.literal("Printer won't put down temporary blocks").formatted(Formatting.YELLOW));
							return 1;
						}))
						.then(literal("item").then(argument("id", com.mojang.brigadier.arguments.StringArgumentType.greedyString()).executes(ctx -> {
							String id = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "id").trim();
							Identifier ident = Identifier.tryParse(id.contains(":") ? id : "minecraft:" + id);
							if (ident == null || !(net.minecraft.registry.Registries.ITEM.get(ident) instanceof BlockItem)) {
								ctx.getSource().sendError(Text.literal("Not a block item: " + id));
								return 0;
							}
							scaffoldId = ident.toString();
							ctx.getSource().sendFeedback(Text.literal("Temporary blocks: " + scaffoldId + " (dirt / cobblestone / netherrack if you run out)").formatted(Formatting.GREEN));
							return 1;
						}))))
				.then(literal("sprint")
						.then(literal("on").executes(ctx -> {
							sprint = true;
							ctx.getSource().sendFeedback(Text.literal("Printer sprints on long walks").formatted(Formatting.GREEN));
							return 1;
						}))
						.then(literal("off").executes(ctx -> {
							sprint = false;
							ctx.getSource().sendFeedback(Text.literal("Printer won't sprint").formatted(Formatting.YELLOW));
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
							badSides.clear();
							misplaced.clear();
			scaffoldTries.clear();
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
				.then(literal("speed").then(argument("perSecond", DoubleArgumentType.doubleArg(0.5, 60)).executes(ctx -> {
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
					ctx.getSource().sendFeedback(Text.literal("Items from the inventory go into an empty hotbar slot, else one not needed here (slot " + (swapSlot + 1) + " first)").formatted(Formatting.GREEN));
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
			edgePos = null;
		} else {
			skipUntil.clear();
			layerSkip.clear();
			edgePos = null;
			breakCounts.clear();
			badSides.clear();
			misplaced.clear();
			scaffoldTries.clear();
			placeFails.clear();
			badSpots.clear();
			badSpotsAt.clear();
			curLayer = Integer.MIN_VALUE;
			layerScanTicks = 1000;
			grid = null;
			escaping = false;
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
		}
		checkPlaced(client);
		if (breakPos != null) {
			tickBreak(client, schem);
			return;
		}
		updateCurLayer(client, schem);
		if (edgePos != null && !walk) {
			edgePos = null; // walking was turned off: stay put
			stopWalking(client);
		}
		if (edgePos != null) {
			edgeTick(client);
			return;
		}
		budget = Math.min(budget + perSecond / 20.0, Math.max(2, perSecond / 20.0 + 1));
		if (budget >= 1 && breakTemps(client, schem)) {
			budget -= 1;
			return;
		}
		if (budget >= 1 && fix && startBreak(client, schem)) {
			budget -= 1;
			return;
		}
		// as many blocks this tick as the speed allows (several per tick at high speeds), all without moving the camera
		for (int n = 0; n < 6 && budget >= 1; n++) {
			if (fixSettings(client, schem) || placeOne(client, schem)) {
				budget -= 1;
			} else {
				break;
			}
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
		return findMissing(client, schem, radius, below, above, Integer.MIN_VALUE);
	}

	/** With {@code onlyDy}: just that one layer (relative to your feet), which is much quicker over a big area. */
	private static java.util.List<Missing> findMissing(MinecraftClient client, World schem, double radius, int below, int above, int onlyDy) {
		ClientPlayerEntity p = client.player;
		Vec3d eye = p.getEyePos();
		int r = (int) Math.ceil(radius);
		BlockPos feet = p.getBlockPos();
		java.util.List<Missing> out = new java.util.ArrayList<>();
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int dx = -r; dx <= r; dx++) {
			for (int dz = -r; dz <= r; dz++) {
				for (int dy = -below; dy <= above; dy++) {
					if (onlyDy != Integer.MIN_VALUE && dy != onlyDy) {
						continue;
					}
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
					if (have == want || !(have.isReplaceable() || isHalfSlabToDouble(have, want)) || (fix && snowBreak && isSnow(have) && !isSnow(want))) {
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
		edgeCand = null;
		java.util.List<Missing> nearby = findMissing(client, schem, range, (int) Math.ceil(range) + 2, (int) Math.ceil(range) + 2);
		neededItems.clear();
		for (Missing miss : nearby) {
			neededItems.add(miss.want().getBlock().asItem());
		}
		for (Missing miss : nearby) {
			BlockPos pos = miss.pos();
			if (curLayer != Integer.MIN_VALUE && pos.getY() != curLayer) {
				continue; // bottom layer first
			}
			Long rest = skipUntil.get(pos);
			if (rest != null && rest > System.nanoTime()) {
				continue; // tried and failed recently
			}
			if (placed.containsKey(pos)) {
				continue; // just placed: wait to see if the server keeps it before clicking again
			}
			if (nearBadSpot(pos, p.getBlockPos())) {
				continue; // failed 3 times from here: only from somewhere else
			}
			if (p.getBoundingBox().intersects(new net.minecraft.util.math.Box(pos)) && !isHalfSlabToDouble(client.world.getBlockState(pos), miss.want())) {
				continue; // would place it inside yourself
			}
			Item item = miss.want().getBlock().asItem();
			if (!hasItem(p, item)) {
				continue;
			}
			boolean supported = hasSupport(client, pos, miss.want());
			if (scaffold && scaffoldTries.getOrDefault(pos, 0) < 5 && (!supported || !canPlaceRight(client, pos, miss.want()))) {
				// nothing to click on that gives the right facing (or nothing at all): put a temporary block next to it
				Item tempItem = scaffoldItem(p);
				if (tempItem != null) {
					Block tempBlock = ((BlockItem) tempItem).getBlock();
					BlockPos n = scaffoldSpot(client, schem, pos, miss.want(), tempBlock);
					if (n != null && escapes(client, schem, p.getBlockPos(), n)) {
						if (++tries > 12) {
							break;
						}
						if (!holdItem(client, tempItem)) {
							return false;
						}
						Placement th = findPlacement(client, n, tempBlock.getDefaultState());
						if (th != null) {
							placeNow(client, th, n, tempBlock.getDefaultState());
							temps.put(n, new Temp(tempBlock, pos, System.nanoTime()));
							scaffoldTries.merge(pos, 1, Integer::sum);
							lastPlacedAt = System.nanoTime();
							return true;
						}
					}
				}
			}
			if (!supported) {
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
				// the face that gives the right facing can't be seen from here (e.g. the end of the log you're
				// standing on, for the next log of a beam): sneak to the edge, lean over and click it from there
				// (only once nothing else can be placed from here, and you're not walking somewhere)
				if (lean && walk && edgeCand == null && edgePos == null) {
					edgeCand = pos;
					edgeCandWant = miss.want();
				}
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
			// tell the server we look the right way, click, and look back: all in this tick, and your camera never moves
			placeNow(client, how, pos, miss.want());
			lastPlacedAt = System.nanoTime();
			return true;
		}
		if (edgeCand != null && p.isOnGround() && walkIdx >= walkPath.size() && p.getVelocity().horizontalLength() < 0.08
				&& System.nanoTime() - lastPlacedAt > 400_000_000L) {
			BlockPos cell = p.getBlockPos();
			Vec3d at = edgeSpot(client, cell.getX(), cell.getZ(), cell.getY(), edgeCand, edgeCandWant);
			if (at != null) {
				edgePos = edgeCand;
				edgeWant = edgeCandWant;
				edgePt = at;
				edgeUntil = System.nanoTime() + 4_000_000_000L;
			}
		}
		edgeCand = null;
		return false;
	}

	/** Leaning over an edge to place a block: the block, and where to stand (sneaking). */
	private static BlockPos edgePos, edgeCand;
	private static BlockState edgeWant, edgeCandWant;
	/** Lean over edges (sneaking) to reach faces you can't see from the middle of a block. */
	private static boolean lean = true;
	private static Vec3d edgePt;
	private static long edgeUntil;

	/** Sneaking, your middle can be up to 0.8 past the middle of the block you stand on; 0.7 is safely on it. */
	private static final double EDGE_OUT = 0.7, SNEAK_EYE = 1.27;

	/**
	 * Standing on block column (x, z) at feet level y: a spot at one of its edges (sneaking) from which {@code pos}
	 * can be placed the right way, as a real player would by leaning over the edge. Null if none.
	 */
	private static Vec3d edgeSpot(MinecraftClient client, int x, int z, int y, BlockPos pos, BlockState want) {
		World w = client.world;
		BlockPos feet = new BlockPos(x, y, z);
		if (w.getBlockState(feet.down()).getCollisionShape(w, feet.down()).isEmpty()) {
			return null; // nothing to stand on
		}
		for (Direction h : Direction.Type.HORIZONTAL) {
			BlockPos side = feet.offset(h);
			if (!w.getBlockState(side).getCollisionShape(w, side).isEmpty() || !w.getBlockState(side.up()).getCollisionShape(w, side.up()).isEmpty()) {
				continue; // a wall there: you can't lean out that way
			}
			double cx = x + 0.5 + h.getOffsetX() * EDGE_OUT, cz = z + 0.5 + h.getOffsetZ() * EDGE_OUT;
			if (new net.minecraft.util.math.Box(cx - 0.3, y, cz - 0.3, cx + 0.3, y + 1.5, cz + 0.3).intersects(new net.minecraft.util.math.Box(pos))) {
				continue; // you'd be in the way of the block
			}
			if (findPlacement(client, pos, want, new Vec3d(cx, y + SNEAK_EYE, cz), true) != null) {
				return new Vec3d(cx, y, cz);
			}
		}
		return null;
	}

	/** Sneaks to the edge spot, then places the block from there. */
	private static void edgeTick(MinecraftClient client) {
		ClientPlayerEntity p = client.player;
		long now = System.nanoTime();
		BlockState have = client.world.getBlockState(edgePos);
		boolean stillMissing = have != edgeWant && (have.isReplaceable() || isHalfSlabToDouble(have, edgeWant));
		if (!stillMissing || now > edgeUntil || !p.isOnGround() && p.getVelocity().y < -0.2) {
			if (stillMissing) {
				skipUntil.put(edgePos, now + 30_000_000_000L); // couldn't do it: try others for a while
			}
			edgePos = null;
			stopWalking(client);
			return;
		}
		client.options.sneakKey.setPressed(true); // sneaking: you can't walk off the edge
		sneakHold = 3;
		double dx = edgePt.x - p.getX(), dz = edgePt.z - p.getZ();
		double d = Math.sqrt(dx * dx + dz * dz);
		if (p.isSneaking() && holdItem(client, edgeWant.getBlock().asItem())) {
			Placement how = findPlacement(client, edgePos, edgeWant);
			if (how != null && !p.getBoundingBox().intersects(new net.minecraft.util.math.Box(edgePos))) {
				stopWalking(client);
				placeNow(client, how, edgePos, edgeWant);
				lastPlacedAt = now;
				edgePos = null;
				return;
			}
		}
		if (d > 0.05) {
			float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
			p.setYaw(yaw);
			p.setHeadYaw(yaw);
			setWalkKeys(client, p.isSneaking(), false);
		} else {
			stopWalking(client);
		}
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

	/** Blocks placed and when, to check the server kept them. */
	private record Placed(Block block, BlockState want, Direction side, long at, BlockPos from) {
	}

	/** Spots you stood on when a block failed 3 times there: that block is only tried again from somewhere else. */
	private static final java.util.Map<BlockPos, java.util.List<BlockPos>> badSpots = new java.util.HashMap<>();
	private static final java.util.Map<BlockPos, Long> badSpotsAt = new java.util.HashMap<>();

	/** Standing at {@code cell}, is that where placing {@code target} already failed 3 times (within the last minute)? */
	private static boolean nearBadSpot(BlockPos target, BlockPos cell) {
		var list = badSpots.get(target);
		if (list == null) {
			return false;
		}
		Long at = badSpotsAt.get(target);
		if (at == null || System.nanoTime() - at > 60_000_000_000L) {
			badSpots.remove(target);
			badSpotsAt.remove(target);
			return false;
		}
		for (BlockPos b : list) {
			if (Math.abs(b.getX() - cell.getX()) <= 1 && Math.abs(b.getZ() - cell.getZ()) <= 1 && Math.abs(b.getY() - cell.getY()) <= 1) {
				return true;
			}
		}
		return false;
	}

	/** Faces that gave the wrong facing/axis on the server for a spot: not clicked again there. */
	private static final java.util.Map<BlockPos, java.util.EnumSet<Direction>> badSides = new java.util.HashMap<>();

	/** Spots the printer itself placed facing the wrong way: broken and placed again, on any layer. */
	private static final java.util.Set<BlockPos> misplaced = new java.util.HashSet<>();

	private static final java.util.Map<BlockPos, Placed> placed = new java.util.HashMap<>();

	private static void placeNow(MinecraftClient client, Placement how, BlockPos pos, BlockState want) {
		ClientPlayerEntity p = client.player;
		float yaw = p.getYaw(), pitch = p.getPitch();
		boolean ground = p.isOnGround();
		p.setYaw(how.yaw);
		p.setPitch(how.pitch);
		client.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(how.yaw, how.pitch, ground, p.horizontalCollision));
		client.interactionManager.interactBlock(p, Hand.MAIN_HAND, how.hit);
		p.swingHand(Hand.MAIN_HAND);
		p.setYaw(yaw);
		p.setPitch(pitch);
		client.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(yaw, pitch, ground, p.horizontalCollision));
		placed.put(pos, new Placed(want.getBlock(), want, how.hit.getSide(), System.nanoTime(), p.getBlockPos()));
		layerFails = 0;
	}

	/** After 0.6 s: did the server keep it? Spots it refuses twice are rested for 30 s. */
	private static void checkPlaced(MinecraftClient client) {
		if (verifyPos != null) {
			placed.put(verifyPos, new Placed(verifyBlock, null, null, verifyAt, client.player.getBlockPos()));
			verifyPos = null;
		}
		long now = System.nanoTime();
		var it = placed.entrySet().iterator();
		while (it.hasNext()) {
			var e = it.next();
			if (now - e.getValue().at() < 600_000_000L) {
				continue;
			}
			BlockPos pos = e.getKey();
			BlockState have = client.world.getBlockState(pos);
			Placed pl = e.getValue();
			if (have.getBlock() == pl.block() && pl.want() != null && !placementMatches(have, pl.want())
					&& !isHalfSlabToDouble(have, pl.want())) {
				// the server turned it a different way than we worked out (e.g. a log standing up): never click
				// that face for this spot again, and break it so it gets placed again the right way
				if (pl.side() != null) {
					badSides.computeIfAbsent(pos, k -> java.util.EnumSet.noneOf(Direction.class)).add(pl.side());
				}
				misplaced.add(pos);
				it.remove();
				continue;
			}
			if (have.getBlock() != pl.block()) {
				if (placeFails.merge(pos, 1, Integer::sum) >= 3) {
					// 3 tries from here and the server never kept it: try it from another spot
					placeFails.remove(pos);
					var list = badSpots.computeIfAbsent(pos, k -> new java.util.ArrayList<>());
					list.add(pl.from());
					badSpotsAt.put(pos, now);
					if (list.size() >= 3) {
						skipUntil.put(pos, now + 60_000_000_000L); // 3 spots, 9 tries: leave it for a minute
						badSpots.remove(pos);
						badSpotsAt.remove(pos);
					}
					if (client.player != null) {
						client.player.sendMessage(Text.literal("Printer: couldn't place " + pl.block().getName().getString() + " at " + pos.toShortString()
								+ " from here, trying from somewhere else").formatted(Formatting.YELLOW), true);
					}
					if (walkTarget != null && walkTarget.equals(pos)) {
						walkPath.clear();
						walkTarget = null; // pick a new spot to stand
					}
				}
			} else {
				placeFails.remove(pos);
			}
			it.remove();
		}
	}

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
		if (!forward) {
			client.options.sprintKey.setPressed(false);
		}
	}

	/** Sprint on long straight stretches of a walk. */
	private static boolean sprint = true;

	// ---------------------------------------------------------------- temporary blocks to place against

	private static boolean scaffold = true;
	private static String scaffoldId = "minecraft:dirt";
	private static final String[] SCAFFOLD_SPARES = {"minecraft:dirt", "minecraft:cobblestone", "minecraft:netherrack",
			"minecraft:cobbled_deepslate", "minecraft:coarse_dirt"};

	/** A temporary block, the spot it was put down for, and when. */
	private record Temp(Block block, BlockPos forPos, long at) {
	}

	private static final java.util.Map<BlockPos, Temp> temps = new java.util.HashMap<>();

	/** How many temporary blocks were put down for each spot (at most 5, so it can't loop forever). */
	private static final java.util.Map<BlockPos, Integer> scaffoldTries = new java.util.HashMap<>();

	/** The temporary block item you have (the chosen one first), or null. */
	private static Item scaffoldItem(ClientPlayerEntity p) {
		java.util.List<String> ids = new java.util.ArrayList<>();
		ids.add(scaffoldId);
		ids.addAll(java.util.List.of(SCAFFOLD_SPARES));
		for (String id : ids) {
			Identifier ident = Identifier.tryParse(id);
			if (ident == null) {
				continue;
			}
			Item it = net.minecraft.registry.Registries.ITEM.get(ident);
			if (it instanceof BlockItem && hasItem(p, it)) {
				return it;
			}
		}
		return null;
	}

	/**
	 * Where a temporary block would let {@code pos} be placed facing the right way (clicked from where you are
	 * now): an empty spot next to it that the schematic leaves empty, that can itself be placed. Null if none.
	 */
	private static BlockPos scaffoldSpot(MinecraftClient client, World schem, BlockPos pos, BlockState want, Block temp) {
		ClientPlayerEntity p = client.player;
		Vec3d eye = p.getEyePos();
		Block block = want.getBlock();
		ItemStack stack = new ItemStack(block.asItem());
		float oldYaw = p.getYaw(), oldPitch = p.getPitch();
		var bad = badSides.get(pos);
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		try {
			for (Direction d : Direction.values()) {
				BlockPos n = pos.offset(d);
				BlockState have = client.world.getBlockState(n);
				if (!(have.isAir() || (have.isReplaceable() && have.getFluidState().isEmpty())) || !schem.getBlockState(n).isAir()) {
					continue; // only where nothing is and nothing will be
				}
				if (p.getBoundingBox().intersects(new net.minecraft.util.math.Box(n)) || temps.containsKey(n)) {
					continue;
				}
				Direction face = d.getOpposite(); // the temporary block's face touching our spot
				if (bad != null && bad.contains(face)) {
					continue;
				}
				Vec3d normal = new Vec3d(face.getOffsetX(), face.getOffsetY(), face.getOffsetZ());
				Vec3d faceCenter = Vec3d.ofCenter(n).add(normal.multiply(0.5));
				if (eye.subtract(faceCenter).dotProduct(normal) <= 0.05) {
					continue; // you couldn't see that face afterwards
				}
				boolean works = false;
				double[] grid = {0.5, 0.25, 0.75};
				for (double u : grid) {
					for (double v : grid) {
						Vec3d pt = facePoint(n, face, u, v);
						if (works || eye.distanceTo(pt) > range - 0.3) {
							continue;
						}
						BlockHitResult ray = client.world.raycast(new net.minecraft.world.RaycastContext(eye, pt,
								net.minecraft.world.RaycastContext.ShapeType.OUTLINE, net.minecraft.world.RaycastContext.FluidHandling.NONE, p));
						if (ray.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK && ray.getPos().distanceTo(pt) > 0.05) {
							continue; // something in the way
						}
						Vec3d to = pt.subtract(eye);
						p.setYaw((float) Math.toDegrees(Math.atan2(-to.x, to.z)));
						p.setPitch((float) -Math.toDegrees(Math.atan2(to.y, Math.sqrt(to.x * to.x + to.z * to.z))));
						BlockState result = block.getPlacementState(new ItemPlacementContext(p, Hand.MAIN_HAND, stack, new BlockHitResult(pt, face, n, false)));
						works = result != null && placementMatches(result, want);
					}
				}
				p.setYaw(oldYaw);
				p.setPitch(oldPitch);
				if (!works) {
					continue;
				}
				BlockPos put = n;
				double extra = 0;
				if (!hasSupport(client, n, temp.getDefaultState()) || findPlacement(client, n, temp.getDefaultState(), eye, true) == null) {
					// nothing to hold the temporary block up: put a second one further out (e.g. 2 below a log
					// standing up, down to the ground, or 2 above it, up to a ceiling) and this one on it next
					BlockPos n2 = n.offset(d);
					BlockState h2 = client.world.getBlockState(n2);
					if (!(h2.isAir() || (h2.isReplaceable() && h2.getFluidState().isEmpty())) || !schem.getBlockState(n2).isAir()
							|| p.getBoundingBox().intersects(new net.minecraft.util.math.Box(n2)) || temps.containsKey(n2)
							|| !hasSupport(client, n2, temp.getDefaultState()) || findPlacement(client, n2, temp.getDefaultState(), eye, true) == null) {
						continue;
					}
					put = n2;
					extra = 4; // two blocks: only if one won't do
				}
				double dist = eye.squaredDistanceTo(Vec3d.ofCenter(n)) + extra;
				if (dist < bestD) {
					bestD = dist;
					best = put;
				}
			}
		} catch (Throwable t) {
			return null;
		} finally {
			p.setYaw(oldYaw);
			p.setPitch(oldPitch);
		}
		return best;
	}

	/** Breaks a temporary block once the block it was for is in (or after 20 s). True if busy with that. */
	private static boolean breakTemps(MinecraftClient client, World schem) {
		if (temps.isEmpty()) {
			return false;
		}
		ClientPlayerEntity p = client.player;
		long now = System.nanoTime();
		var it = temps.entrySet().iterator();
		while (it.hasNext()) {
			var e = it.next();
			BlockPos n = e.getKey();
			Temp t = e.getValue();
			BlockState have = client.world.getBlockState(n);
			if (have.getBlock() != t.block()) {
				if (now - t.at() > 2_000_000_000L || have.isAir() && now - t.at() > 1_000_000_000L) {
					it.remove(); // gone (or the server never placed it)
				}
				continue;
			}
			BlockState forHave = client.world.getBlockState(t.forPos());
			BlockState forWant = schem.getBlockState(t.forPos());
			boolean done = forHave.getBlock() == forWant.getBlock() && placementMatches(forHave, forWant);
			if (!done && now - t.at() < 20_000_000_000L) {
				continue;
			}
			Object[] face = visibleFace(client, n);
			if (face == null) {
				continue; // break it when you can see it
			}
			int tool = bestTool(p, have);
			if (tool >= 0 && !holdSlot(client, tool)) {
				return true;
			}
			breakPos = n;
			breakAim = (Vec3d) face[0];
			breakSide = (Direction) face[1];
			breakTicks = 0;
			breakStarted = false;
			aimAt(p, breakAim);
			return true;
		}
		return false;
	}

	// ---------------------------------------------------------------- bottom layer first

	/** The lowest Y that still has work (a block to place, or a wrong one to fix); MIN_VALUE = none. */
	private static int curLayer = Integer.MIN_VALUE;
	private static int layerScanTicks = 1000;

	/** Scan progress: one Y layer per tick, so a big area never freezes the game. */
	private static int scanY = Integer.MIN_VALUE, scanHi;

	/** Layers with work that can't be reached from where you are (e.g. the floor below while you're on a wall): Y -> until. */
	private static final java.util.Map<Integer, Long> layerSkip = new java.util.HashMap<>();
	private static int layerFails, layerFailsY = Integer.MIN_VALUE;

	/** Blocks the build still needs nearby that aren't in your inventory, e.g. "dark oak slab (12), spruce log (3)"; null if none. */
	private static String missingItems(MinecraftClient client, World schem) {
		java.util.Map<Item, Integer> need = new java.util.LinkedHashMap<>();
		for (Missing miss : findMissing(client, schem, 34, 8, 10)) {
			Item it = miss.want().getBlock().asItem();
			if (!hasItem(client.player, it)) {
				need.merge(it, 1, Integer::sum);
			}
		}
		if (need.isEmpty()) {
			return null;
		}
		StringBuilder sb = new StringBuilder();
		for (var e : need.entrySet()) {
			if (sb.length() > 0) {
				sb.append(", ");
			}
			sb.append(e.getKey().getName().getString()).append(" (").append(e.getValue()).append(")");
		}
		return sb.toString();
	}

	/** /printer why: what the printer thinks about the nearest block it still has to place (and the nearest wrong one). */
	private static int why(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource src) {
		MinecraftClient client = MinecraftClient.getInstance();
		ClientPlayerEntity p = client.player;
		World schem = schematicWorld();
		if (p == null || schem == null) {
			src.sendFeedback(Text.literal("Printer: no schematic loaded").formatted(Formatting.RED));
			return 0;
		}
		long now = System.nanoTime();
		StringBuilder layers = new StringBuilder();
		for (var e : layerSkip.entrySet()) {
			if (e.getValue() > now) {
				layers.append(" Y").append(e.getKey());
			}
		}
		src.sendFeedback(Text.literal("Printer: " + (enabled ? "on" : "off") + ", walk " + (walk ? "on" : "off")
				+ ", layer " + (curLayer == Integer.MIN_VALUE ? "none" : "Y" + curLayer)
				+ (layerMin != Integer.MIN_VALUE || layerMax != Integer.MAX_VALUE ? " (only Y " + (layerMin == Integer.MIN_VALUE ? "..." : layerMin) + " to " + (layerMax == Integer.MAX_VALUE ? "..." : layerMax) + ")" : "")
				+ (layers.length() > 0 ? ", resting:" + layers : "")
				+ (walkTarget != null ? ", walking to " + walkTarget.toShortString() : "")).formatted(Formatting.AQUA));
		java.util.List<Missing> all = findMissing(client, schem, 34, 8, 10);
		if (all.isEmpty()) {
			src.sendFeedback(Text.literal("Nothing missing within 34 blocks (in the layers it builds)").formatted(Formatting.GREEN));
		}
		all.sort(java.util.Comparator.comparingDouble(Missing::dist));
		int shown = 0;
		for (Missing miss : all) {
			if (shown++ >= 2) {
				break;
			}
			BlockPos pos = miss.pos();
			BlockState want = miss.want();
			Item it = want.getBlock().asItem();
			Long rest = skipUntil.get(pos);
			boolean item = hasItem(p, it), support = hasSupport(client, pos, want), right = canPlaceRight(client, pos, want);
			Placement how = item ? findPlacement(client, pos, want, p.getEyePos(), true) : null;
			BlockPos cell = p.getBlockPos();
			Vec3d edge = item ? edgeSpot(client, cell.getX(), cell.getZ(), cell.getY(), pos, want) : null;
			StringBuilder props = new StringBuilder();
			for (Property<?> prop : want.getProperties()) {
				if (PLACEMENT_PROPS.contains(prop.getName())) {
					props.append(" ").append(prop.getName()).append("=").append(want.get(prop));
				}
			}
			src.sendFeedback(Text.literal("Missing at " + pos.toShortString() + " (" + String.format("%.1f", miss.dist()) + " away): "
					+ it.getName().getString() + props).formatted(Formatting.WHITE));
			src.sendFeedback(Text.literal("  in inventory: " + yn(item) + "  something to place on: " + yn(support)
					+ "  a face that gives that facing: " + yn(right)
					+ (rest != null && rest > now ? "  resting " + (rest - now) / 1_000_000_000L + " s" : "")
					+ (badSides.containsKey(pos) ? "  bad faces " + badSides.get(pos) : "")).formatted(Formatting.GRAY));
			src.sendFeedback(Text.literal("  from where you stand: " + (how != null ? "can place it (clicking " + how.hit.getSide() + " face)"
					: edge != null ? "can place it by leaning over the edge" : "can't place it the right way")
					+ (curLayer != Integer.MIN_VALUE && pos.getY() != curLayer ? "  (not the layer being built)" : "")).formatted(Formatting.GRAY));
			if (how == null && item) {
				for (String line : faceReport(client, pos, want, p.getEyePos())) {
					src.sendFeedback(Text.literal("   " + line).formatted(Formatting.DARK_GRAY));
				}
			}
		}
		BlockPos wrong = nearestWrong(client, schem, 34, now, Integer.MIN_VALUE);
		if (wrong != null) {
			src.sendFeedback(Text.literal("Wrong block at " + wrong.toShortString() + ": " + client.world.getBlockState(wrong).getBlock().getName().getString()
					+ " should be " + schem.getBlockState(wrong).getBlock().getName().getString()
					+ " (broken " + breakCounts.getOrDefault(wrong, 0) + " times)").formatted(Formatting.WHITE));
		}
		return 1;
	}

	/** For each block next to {@code pos}: does clicking it give the right facing, and can you see that face from {@code eye}? */
	private static java.util.List<String> faceReport(MinecraftClient client, BlockPos pos, BlockState want, Vec3d eye) {
		java.util.List<String> out = new java.util.ArrayList<>();
		ClientPlayerEntity p = client.player;
		ItemStack stack = new ItemStack(want.getBlock().asItem());
		float oldYaw = p.getYaw(), oldPitch = p.getPitch();
		try {
			for (Direction d : Direction.values()) {
				BlockPos nb = pos.offset(d);
				BlockState ns = client.world.getBlockState(nb);
				if (ns.isReplaceable() || ns.isAir()) {
					continue;
				}
				Direction face = d.getOpposite();
				Vec3d normal = new Vec3d(face.getOffsetX(), face.getOffsetY(), face.getOffsetZ());
				net.minecraft.util.math.Box box = shapeBox(client, nb);
				String seen = null, gives = "no";
				for (double u : new double[] {0.5, 0.25, 0.75, 0.1, 0.9}) {
					for (double v : new double[] {0.5, 0.25, 0.75, 0.1, 0.9}) {
						Vec3d pt = shapePoint(box, face, u, v);
						Vec3d to = pt.subtract(eye);
						p.setYaw((float) Math.toDegrees(Math.atan2(-to.x, to.z)));
						p.setPitch((float) -Math.toDegrees(Math.atan2(to.y, Math.sqrt(to.x * to.x + to.z * to.z))));
						BlockState r = want.getBlock().getPlacementState(new ItemPlacementContext(p, Hand.MAIN_HAND, stack, new BlockHitResult(pt, face, nb, false)));
						if (r == null || !placementMatches(r, want)) {
							continue;
						}
						gives = "yes";
						if (eye.subtract(shapePoint(box, face, 0.5, 0.5)).dotProduct(normal) <= 0) {
							seen = "faces away from you";
						} else if (eye.distanceTo(pt) > range) {
							seen = "too far (" + String.format("%.1f", eye.distanceTo(pt)) + ")";
						} else {
							BlockHitResult ray = client.world.raycast(new net.minecraft.world.RaycastContext(eye, pt.subtract(normal.multiply(0.02)),
									net.minecraft.world.RaycastContext.ShapeType.OUTLINE, net.minecraft.world.RaycastContext.FluidHandling.NONE, p));
							if (ray.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK && ray.getBlockPos().equals(nb) && ray.getSide() == face) {
								seen = "VISIBLE";
							} else if (ray.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK) {
								seen = "blocked by " + client.world.getBlockState(ray.getBlockPos()).getBlock().getName().getString() + " at " + ray.getBlockPos().toShortString()
										+ (ray.getBlockPos().equals(nb) ? " (" + ray.getSide() + " side)" : "");
							} else {
								seen = "the ray misses it";
							}
						}
						if ("VISIBLE".equals(seen)) {
							break;
						}
					}
					if ("VISIBLE".equals(seen)) {
						break;
					}
				}
				out.add(face + " face of " + ns.getBlock().getName().getString() + " (" + d.asString() + "): right facing " + gives
						+ (seen != null ? ", " + seen : ""));
			}
		} catch (Throwable t) {
			out.add("(couldn't check: " + t + ")");
		} finally {
			p.setYaw(oldYaw);
			p.setPitch(oldPitch);
		}
		return out;
	}

	private static String yn(boolean b) {
		return b ? "yes" : "NO";
	}

	/** Leaves layer {@code y} for 30 s and builds the next layer that has reachable work. */
	private static void skipLayer(MinecraftClient client, int y, long now) {
		layerSkip.put(y, now + 30_000_000_000L);
		layerFails = 0;
		curLayer = Integer.MIN_VALUE;
		scanY = Integer.MIN_VALUE;
		layerScanTicks = 1000; // rescan right away
		walkTarget = null;
		walkPath.clear();
		stopWalking(client);
		client.player.sendMessage(Text.literal("Printer: can't get to anything on layer Y " + y + " from here, doing the layers above for now")
				.formatted(Formatting.YELLOW), true);
	}

	private static void updateCurLayer(MinecraftClient client, World schem) {
		ClientPlayerEntity p = client.player;
		BlockPos feet = p.getBlockPos();
		if (scanY == Integer.MIN_VALUE) {
			if (++layerScanTicks < 10) {
				return;
			}
			layerScanTicks = 0;
			scanY = Math.max(feet.getY() - 8, layerMin == Integer.MIN_VALUE ? -64 : layerMin);
			scanHi = Math.min(feet.getY() + 10, layerMax == Integer.MAX_VALUE ? 320 : layerMax);
		}
		int y = scanY;
		if (y > scanHi) {
			curLayer = Integer.MIN_VALUE; // nothing left
			scanY = Integer.MIN_VALUE;
			return;
		}
		long now = System.nanoTime();
		Long layerRest = layerSkip.get(y);
		if (layerRest != null && layerRest > now) {
			scanY++; // nothing there can be reached from where you are: the layers above go on meanwhile
			return;
		}
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int dx = -40; dx <= 40; dx++) {
			for (int dz = -40; dz <= 40; dz++) {
				m.set(feet.getX() + dx, y, feet.getZ() + dz);
				Long skip = skipUntil.get(m);
				if (skip != null && skip > now) {
					continue;
				}
				BlockState want = schem.getBlockState(m);
				if (want.isAir() || !(want.getBlock().asItem() instanceof BlockItem)) {
					continue;
				}
				BlockState have = client.world.getBlockState(m);
				boolean missing = have != want && (have.isReplaceable() || isHalfSlabToDouble(have, want)) && !(fix && snowBreak && isSnow(have) && !isSnow(want))
						&& hasItem(p, want.getBlock().asItem()) && hasSupport(client, m, want);
				if (missing || (fix && wrongToFix(client, schem, m))) {
					if (y != curLayer && curLayer != Integer.MIN_VALUE) {
						p.sendMessage(Text.literal("Printer: building layer Y " + y).formatted(Formatting.AQUA), true);
					}
					curLayer = y;
					scanY = Integer.MIN_VALUE; // lowest layer with work found: start over in a bit
					return;
				}
			}
		}
		scanY++;
	}

	// ---------------------------------------------------------------- walking

	/** The floor around you on the level you're on: where you can pass, stand, and which spots are outside the build. */
	private static final class Grid {
		int x0, z0, y, size;
		boolean[] clear, pass, stand, out;

		int index(BlockPos p) {
			int i = p.getX() - x0, k = p.getZ() - z0;
			return i < 0 || k < 0 || i >= size || k >= size || p.getY() != y ? -1 : i * size + k;
		}
	}

	private static Grid grid;
	private static int gridTicks = 1000;

	/** A schematic block that's there already or will be soon (this layer or below): counts as a wall. */
	private static boolean schemWall(World schem, BlockPos pos) {
		return !schem.getBlockState(pos).isAir() && (curLayer == Integer.MIN_VALUE || pos.getY() <= curLayer);
	}

	private static Grid makeGrid(MinecraftClient client, World schem) {
		World w = client.world;
		Grid g = new Grid();
		int R = 34;
		g.size = 2 * R + 1;
		BlockPos feet = client.player.getBlockPos();
		g.x0 = feet.getX() - R;
		g.z0 = feet.getZ() - R;
		g.y = feet.getY();
		int n = g.size * g.size;
		g.clear = new boolean[n];
		g.pass = new boolean[n];
		g.stand = new boolean[n];
		g.out = new boolean[n];
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int i = 0; i < g.size; i++) {
			for (int k = 0; k < g.size; k++) {
				int x = g.x0 + i, z = g.z0 + k, idx = i * g.size + k;
				m.set(x, g.y, z);
				BlockState feetState = w.getBlockState(m);
				boolean feetClear = (feetState.getCollisionShape(w, m).isEmpty() || lowSnow(feetState)) && w.getFluidState(m).isEmpty();
				boolean schemFeet = schemWall(schem, m), schemFeetAny = !schem.getBlockState(m).isAir();
				m.set(x, g.y + 1, z);
				boolean headClear = w.getBlockState(m).getCollisionShape(w, m).isEmpty();
				boolean schemHead = schemWall(schem, m), schemHeadAny = !schem.getBlockState(m).isAir();
				m.set(x, g.y - 1, z);
				BlockState under = w.getBlockState(m);
				boolean floor = !under.getCollisionShape(w, m).isEmpty() && w.getFluidState(m).isEmpty()
						&& !(under.getBlock() instanceof net.minecraft.block.FenceBlock) && !(under.getBlock() instanceof net.minecraft.block.WallBlock)
						&& !(under.getBlock() instanceof net.minecraft.block.FenceGateBlock);
				g.clear[idx] = feetClear && headClear && floor;
				g.pass[idx] = feetClear && headClear && !schemFeet && !schemHead;
				g.stand[idx] = g.clear[idx] && !schemFeetAny && !schemHeadAny;
			}
		}
		// outside = connected to the edge of the area without going through (future) walls
		java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
		for (int i = 0; i < g.size; i++) {
			for (int k = 0; k < g.size; k++) {
				if ((i == 0 || k == 0 || i == g.size - 1 || k == g.size - 1) && g.pass[i * g.size + k]) {
					g.out[i * g.size + k] = true;
					q.add(i * g.size + k);
				}
			}
		}
		int[][] d4 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		while (!q.isEmpty()) {
			int c = q.poll(), ci = c / g.size, ck = c % g.size;
			for (int[] d : d4) {
				int ni = ci + d[0], nk = ck + d[1];
				if (ni < 0 || nk < 0 || ni >= g.size || nk >= g.size) {
					continue;
				}
				int nn = ni * g.size + nk;
				if (!g.out[nn] && g.pass[nn]) {
					g.out[nn] = true;
					q.add(nn);
				}
			}
		}
		return g;
	}

	private static Grid currentGrid(MinecraftClient client, World schem) {
		if (grid == null || ++gridTicks >= 20 || grid.index(client.player.getBlockPos()) < 0) {
			grid = makeGrid(client, schem);
			gridTicks = 0;
		}
		return grid;
	}

	/** You're standing somewhere the build will close in around you (inside walls of this layer or below). */
	private static boolean trappedInside(MinecraftClient client, World schem) {
		Grid g = currentGrid(client, schem);
		int i = g.index(client.player.getBlockPos());
		return i >= 0 && !g.out[i] && hasOutside(g);
	}

	private static boolean hasOutside(Grid g) {
		for (boolean b : g.out) {
			if (b) {
				return true;
			}
		}
		return false;
	}

	/** From these eyes, there's a face next to {@code pos} you could see and click to place it. */
	private static boolean canPlaceFrom(MinecraftClient client, Vec3d eye, BlockPos pos, BlockState want) {
		if (isHalfSlabToDouble(client.world.getBlockState(pos), want)) {
			return eye.distanceTo(Vec3d.ofCenter(pos)) <= range - 0.5;
		}
		double[] grid = {0.5, 0.2, 0.8};
		for (Direction d : Direction.values()) {
			BlockPos nb = pos.offset(d);
			BlockState ns = client.world.getBlockState(nb);
			if (ns.isReplaceable() || ns.isAir()) {
				continue;
			}
			Direction face = d.getOpposite();
			Vec3d normal = new Vec3d(face.getOffsetX(), face.getOffsetY(), face.getOffsetZ());
			net.minecraft.util.math.Box nbox = shapeBox(client, nb);
			if (eye.subtract(shapePoint(nbox, face, 0.5, 0.5)).dotProduct(normal) <= 0) {
				continue;
			}
			for (double u : grid) {
				for (double v : grid) {
					Vec3d pt = shapePoint(nbox, face, u, v);
					if (eye.distanceTo(pt) > range - 0.3) {
						continue;
					}
					BlockHitResult ray = client.world.raycast(new net.minecraft.world.RaycastContext(eye, pt.subtract(normal.multiply(0.02)),
							net.minecraft.world.RaycastContext.ShapeType.OUTLINE, net.minecraft.world.RaycastContext.FluidHandling.NONE, client.player));
					if (ray.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK && ray.getBlockPos().equals(nb) && ray.getSide() == face) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/** From these eyes, a face of {@code pos} itself can be seen and hit (for breaking). */
	private static boolean canHitFrom(MinecraftClient client, Vec3d eye, BlockPos pos) {
		net.minecraft.util.math.Box box = shapeBox(client, pos);
		for (Direction face : Direction.values()) {
			Vec3d normal = new Vec3d(face.getOffsetX(), face.getOffsetY(), face.getOffsetZ());
			Vec3d pt = shapePoint(box, face, 0.5, 0.5);
			if (eye.subtract(pt).dotProduct(normal) <= 0 || eye.distanceTo(pt) > range - 0.3) {
				continue;
			}
			BlockHitResult ray = client.world.raycast(new net.minecraft.world.RaycastContext(eye, pt.subtract(normal.multiply(0.05)),
					net.minecraft.world.RaycastContext.ShapeType.OUTLINE, net.minecraft.world.RaycastContext.FluidHandling.NONE, client.player));
			if (ray.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK && ray.getBlockPos().equals(pos)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * When nothing is left within reach: pick the nearest job on the current (lowest) layer, and walk
	 * to a spot outside the build from which that block can really be placed (or broken). Walks only
	 * on the level you're on: never jumps, never climbs walls, never steps off an edge, never stands
	 * where a block still has to go, and never stands inside walls that are going up around it.
	 */
	private static void walkTick(MinecraftClient client, World schem) {
		ClientPlayerEntity p = client.player;
		long now = System.nanoTime();
		Grid g = currentGrid(client, schem);
		int here = g.index(p.getBlockPos());
		escaping = false;
		boolean onTheWay = walkTarget != null && walkIdx < walkPath.size();
		if (breakPos != null || (now - lastPlacedAt < 600_000_000L && !onTheWay)) {
			stopWalking(client); // still working here (blocks within reach get placed while walking past them too)
			reachSince = 0;
			return;
		}
		if (onTheWay && stillWanted(client, schem, walkTarget, now)) {
			walkScanTicks = 0; // keep going where we're going, without stopping to rethink
		} else if (walkTarget == null || ++walkScanTicks >= 40 || !stillWanted(client, schem, walkTarget, now)) {
			walkScanTicks = 0;
			BlockPos old = walkTarget;
			walkTarget = null;
			walkTargetWant = null;
			walkJobs.clear();
			if (curLayer != Integer.MIN_VALUE) {
				int dyLayer = curLayer - p.getBlockPos().getY();
				java.util.List<Missing> all = findMissing(client, schem, 34, Math.max(0, -dyLayer), Math.max(0, dyLayer), dyLayer);
				for (Missing miss : all) {
					if (miss.pos().getY() == curLayer && hasItem(p, miss.want().getBlock().asItem())) {
						walkJobs.add(miss.pos());
					}
				}
				for (Missing miss : all) {
					if (miss.pos().getY() != curLayer) {
						continue;
					}
					Long skip = skipUntil.get(miss.pos());
					if (skip != null && skip > now) {
						continue;
					}
					if (!hasItem(p, miss.want().getBlock().asItem()) || !hasSupport(client, miss.pos(), miss.want())) {
						continue;
					}
					if (miss.pos().equals(old) && walkPath.size() > walkIdx) {
						walkTarget = old; // keep going where we were going
						walkTargetWant = miss.want();
						break;
					}
					walkTarget = miss.pos();
					walkTargetWant = miss.want();
					break;
				}
				if (walkTarget == null && fix) {
					BlockPos wrong = nearestWrong(client, schem, 34, now, curLayer);
					if (wrong != null) {
						walkTarget = wrong;
					}
				}
				if (walkTarget == null) {
					String need = missingItems(client, schem);
					if (need != null && now - lastMessageAt > 10_000_000_000L) {
						lastMessageAt = now;
						p.sendMessage(Text.literal("Printer: you're out of " + need).formatted(Formatting.YELLOW), false);
					}
					skipLayer(client, curLayer, now);
					return;
				}
			}
			if (walkTarget == null) {
				stopWalking(client);
				walkPath.clear();
				if (now - lastMessageAt > 10_000_000_000L) {
					lastMessageAt = now;
					String need = missingItems(client, schem);
					if (need != null) {
						p.sendMessage(Text.literal("Printer: you're out of " + need).formatted(Formatting.YELLOW), false);
						return;
					}
					p.sendMessage(Text.literal("Printer: nothing left I can reach from here (done, out of blocks, or too high)")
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
				if (canWorkFrom(client, p.getEyePos(), walkTarget, walkTargetWant) && facingOkHere(client, walkTarget, walkTargetWant)) {
					walkPath.clear(); // already somewhere it can be done from (and facing the right way)
					walkIdx = 0;
				} else if (!makePath(client, schem, walkTarget, walkTargetWant)) {
					giveUpTarget(client, now);
					return;
				}
			}
		}
		if (walkIdx >= walkPath.size()) {
			stopWalking(client);
			// arrived: the placer / breaker takes over; if it can't do it within a few seconds, move on
			if (reachSince == 0) {
				reachSince = now;
			} else if (now - reachSince > 2_500_000_000L && lastPlacedAt < reachSince) {
				giveUpTarget(client, now);
			}
			return;
		}
		reachSince = 0;
		if (now - walkSince > 60_000_000_000L) {
			giveUpTarget(client, now);
			return;
		}
		if (!followPath(client, now)) {
			if (++walkRepaths <= 1 && makePath(client, schem, walkTarget, walkTargetWant)) {
				walkBestAt = now;
				return;
			}
			giveUpTarget(client, now);
		}
	}

	private static BlockState walkTargetWant;
	private static boolean escaping;
	/** Missing blocks on this layer, to pick a stopping spot that reaches as many of them as possible. */
	private static final java.util.List<BlockPos> walkJobs = new java.util.ArrayList<>();

	/** The walk target still needs doing (not placed on the way, not rested). */
	private static boolean stillWanted(MinecraftClient client, World schem, BlockPos target, long now) {
		if (target == null) {
			return false;
		}
		Long skip = skipUntil.get(target);
		if (skip != null && skip > now) {
			return false;
		}
		if (walkTargetWant == null) {
			return wrongToFix(client, schem, target);
		}
		BlockState have = client.world.getBlockState(target);
		return have != walkTargetWant && (have.isReplaceable() || isHalfSlabToDouble(have, walkTargetWant));
	}

	/** Walkable all the way along a straight line (checking the width of your body too). */
	private static boolean lineClear(Grid g, double ax, double az, double bx, double bz, boolean escape) {
		double dx = bx - ax, dz = bz - az;
		double len = Math.sqrt(dx * dx + dz * dz);
		int steps = Math.max(1, (int) Math.ceil(len / 0.2));
		for (int s = 0; s <= steps; s++) {
			double x = ax + dx * s / steps, z = az + dz * s / steps;
			for (double ox = -0.32; ox <= 0.33; ox += 0.64) {
				for (double oz = -0.32; oz <= 0.33; oz += 0.64) {
					int i = (int) Math.floor(x + ox) - g.x0, k = (int) Math.floor(z + oz) - g.z0;
					if (i < 0 || k < 0 || i >= g.size || k >= g.size || !walkOk(g, i * g.size + k, escape)) {
						return false;
					}
				}
			}
		}
		return true;
	}

	/** First spot found that can place the block at all (facing not checked), for when none gives the right facing. */
	private static int plainGoal = -1;

	/**
	 * Would the block come out facing the right way from there (e.g. a log standing up needs the top of the block
	 * below, an observer/piston facing up or down needs you to look steeply down or up at it)? Remembers the first
	 * spot that fails only on facing, to fall back on.
	 */
	private static boolean facesRightFrom(MinecraftClient client, Vec3d eye, BlockPos target, BlockState want, int cell) {
		if (findPlacement(client, target, want, eye, true) != null) {
			return true;
		}
		BlockPos cellFeet = BlockPos.ofFloored(eye.x, eye.y - 1.62, eye.z);
		if (edgeSpot(client, cellFeet.getX(), cellFeet.getZ(), cellFeet.getY(), target, want) != null) {
			return true; // from the edge of that spot (sneaking, leaning over)
		}
		if (plainGoal < 0) {
			plainGoal = cell;
		}
		return false;
	}

	/**
	 * From where you stand now, the block would come out facing the right way (directly, or by leaning over the
	 * edge). Without this, seeing any face (e.g. the floor under a top slab) counted as "there already", the
	 * printer never walked anywhere better, and gave up on the block after a few seconds.
	 */
	private static boolean facingOkHere(MinecraftClient client, BlockPos target, BlockState want) {
		if (want == null) {
			return true;
		}
		ClientPlayerEntity p = client.player;
		if (nearBadSpot(target, p.getBlockPos())) {
			return false; // it already failed from here
		}
		if (findPlacement(client, target, want, p.getEyePos(), true) != null) {
			return true;
		}
		BlockPos cell = p.getBlockPos();
		return lean && walk && edgeSpot(client, cell.getX(), cell.getZ(), cell.getY(), target, want) != null;
	}

	private static boolean canWorkFrom(MinecraftClient client, Vec3d eye, BlockPos target, BlockState want) {
		return want != null ? canPlaceFrom(client, eye, target, want) : canHitFrom(client, eye, target);
	}

	/** Steps along walkPath. False when stuck. */
	private static boolean followPath(MinecraftClient client, long now) {
		ClientPlayerEntity p = client.player;
		if (walkIdx >= walkPath.size()) {
			stopWalking(client);
			return true;
		}
		// head for the furthest waypoint that can be reached in a straight line (smooth diagonals, no zigzag)
		if (grid != null) {
			while (walkIdx + 1 < walkPath.size()) {
				Vec3d nx = walkPath.get(walkIdx + 1);
				if (!lineClear(grid, p.getX(), p.getZ(), nx.x, nx.z, escaping)) {
					break;
				}
				walkIdx++;
				walkBest = Double.MAX_VALUE;
				walkBestAt = now;
			}
		}
		Vec3d wp = walkPath.get(walkIdx);
		double dx = wp.x - p.getX(), dz = wp.z - p.getZ();
		double d = Math.sqrt(dx * dx + dz * dz);
		if (d < walkBest - 0.1) {
			walkBest = d;
			walkBestAt = now;
		}
		boolean last = walkIdx == walkPath.size() - 1;
		if (d < (last ? 0.25 : 0.6)) {
			walkIdx++;
			walkBest = Double.MAX_VALUE;
			walkBestAt = now;
			if (walkIdx >= walkPath.size()) {
				stopWalking(client);
			}
			return true;
		}
		if (now - walkBestAt > 3_000_000_000L) {
			stopWalking(client);
			return false;
		}
		float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
		// turn smoothly instead of snapping, and keep walking through gentle turns
		float diff = net.minecraft.util.math.MathHelper.wrapDegrees(yaw - p.getYaw());
		float step = Math.min(Math.abs(diff), 12f + Math.abs(diff) * 0.35f);
		p.setYaw(p.getYaw() + Math.copySign(step, diff));
		p.setHeadYaw(p.getYaw());
		// ease off near the last spot so you don't slide past it (or off an edge)
		boolean go = Math.abs(diff) < 60 && (!last || d > 0.7 || p.getVelocity().horizontalLength() < 0.06);
		setWalkKeys(client, go, false);
		double left = d;
		for (int i = walkIdx + 1; i < walkPath.size(); i++) {
			left += walkPath.get(i).distanceTo(walkPath.get(i - 1));
		}
		client.options.sprintKey.setPressed(sprint && go && Math.abs(diff) < 20 && left > 4 && (!last || d > 3));
		return true;
	}

	private static void giveUpTarget(MinecraftClient client, long now) {
		if (walkTarget != null) {
			skipUntil.put(walkTarget, now + 30_000_000_000L); // can't get there / place it: try others for a while
			int y = walkTarget.getY();
			if (y != layerFailsY) {
				layerFailsY = y;
				layerFails = 0;
			}
			if (y == curLayer && ++layerFails >= 3) {
				skipLayer(client, y, now); // three in a row on this layer: none of it can be reached from here
				return;
			}
		}
		walkTarget = null;
		walkPath.clear();
		reachSince = 0;
		stopWalking(client);
	}

	/**
	 * Shortest flat path (8 directions, no corner cutting) over spots outside the build to the
	 * nearest one from which {@code target} can be placed (or broken). With a null target: the
	 * nearest spot outside the build, for getting out from inside walls.
	 */
	private static boolean makePath(MinecraftClient client, World schem, BlockPos target, BlockState want) {
		ClientPlayerEntity p = client.player;
		Grid g = makeGrid(client, schem);
		grid = g;
		gridTicks = 0;
		walkPath.clear();
		walkIdx = 0;
		int size = g.size;
		int start = g.index(p.getBlockPos());
		if (start < 0) {
			return false;
		}
		boolean escape = target == null;
		double[] dist = new double[size * size];
		int[] prev = new int[size * size];
		java.util.Arrays.fill(dist, Double.MAX_VALUE);
		dist[start] = 0;
		prev[start] = -1;
		Vec3d tc = target == null ? null : Vec3d.ofCenter(target);
		double reach = range - 0.3;
		java.util.PriorityQueue<double[]> q = new java.util.PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
		q.add(new double[] {0, start});
		int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
		int goal = -1;
		plainGoal = -1;
		double firstGoalDist = -1, bestScore = -1e18, plainDist = -1;
		int checked = 0;
		while (!q.isEmpty()) {
			double[] cur = q.poll();
			int c = (int) cur[1];
			if (cur[0] > dist[c]) {
				continue;
			}
			int ci = c / size, ck = c % size;
			if (escape) {
				if (g.out[c] && g.stand[c]) {
					goal = c;
					break;
				}
			} else {
				if (firstGoalDist >= 0 && (cur[0] > firstGoalDist + 4 || checked >= 40)) {
					break; // looked far enough past the first spot that works
				}
				if (plainGoal >= 0 && plainDist < 0) {
					plainDist = cur[0];
				}
				if (firstGoalDist < 0 && plainDist >= 0 && cur[0] > plainDist + 6) {
					break; // no spot nearby gives the right facing
				}
				double ex = g.x0 + ci + 0.5, ez = g.z0 + ck + 0.5;
				if (tc.squaredDistanceTo(ex, g.y + 1.62, ez) <= reach * reach
						&& !new net.minecraft.util.math.Box(g.x0 + ci + 0.2, g.y, g.z0 + ck + 0.2, g.x0 + ci + 0.8, g.y + 1.8, g.z0 + ck + 0.8)
								.intersects(new net.minecraft.util.math.Box(target))
						&& !nearBadSpot(target, new BlockPos(g.x0 + ci, g.y, g.z0 + ck))
						&& canWorkFrom(client, new Vec3d(ex, g.y + 1.62, ez), target, want)
						&& (want == null || facesRightFrom(client, new Vec3d(ex, g.y + 1.62, ez), target, want, c))) {
					if (firstGoalDist < 0) {
						firstGoalDist = cur[0];
					}
					checked++;
					// how many other missing blocks can be reached from here: stop where there's the most work
					int covers = 0;
					for (BlockPos j : walkJobs) {
						double jx = j.getX() + 0.5 - ex, jy = j.getY() + 0.5 - (g.y + 1.62), jz = j.getZ() + 0.5 - ez;
						if (jx * jx + jy * jy + jz * jz <= reach * reach) {
							covers++;
						}
					}
					double score = covers - cur[0] * 0.35;
					if (score > bestScore) {
						bestScore = score;
						goal = c;
					}
				}
			}
			for (int[] d : dirs) {
				int ni = ci + d[0], nk = ck + d[1];
				if (ni < 0 || nk < 0 || ni >= size || nk >= size) {
					continue;
				}
				int n = ni * size + nk;
				if (!walkOk(g, n, escape) || (d[0] != 0 && d[1] != 0 && (!walkOk(g, ni * size + ck, escape) || !walkOk(g, ci * size + nk, escape)))) {
					continue;
				}
				double nd = dist[c] + (d[0] != 0 && d[1] != 0 ? 1.4142 : 1.0);
				if (nd < dist[n] - 1e-9) {
					dist[n] = nd;
					prev[n] = c;
					q.add(new double[] {nd, n});
				}
			}
		}
		if (goal < 0) {
			goal = plainGoal; // nowhere gives the right facing: go where it can at least be placed
		}
		if (goal < 0) {
			return false;
		}
		java.util.ArrayList<Vec3d> cells = new java.util.ArrayList<>();
		for (int c = goal; c >= 0 && c != start; c = prev[c]) {
			cells.add(0, new Vec3d(g.x0 + c / size + 0.5, g.y, g.z0 + c % size + 0.5));
		}
		// straighten it: keep only the corners (each waypoint is the furthest one reachable in a straight line)
		double cx = p.getX(), cz = p.getZ();
		int i = 0;
		while (i < cells.size()) {
			int far = i;
			for (int j = cells.size() - 1; j > i; j--) {
				if (lineClear(g, cx, cz, cells.get(j).x, cells.get(j).z, escape)) {
					far = j;
					break;
				}
			}
			Vec3d w = cells.get(far);
			walkPath.add(w);
			cx = w.x;
			cz = w.z;
			i = far + 1;
		}
		return true;
	}

	/**
	 * Placing {@code pos} won't wall you in: you're standing outside the walls of this layer (walls of
	 * this layer count as built already, so placing one of them can't close you in from out there).
	 */
	private static boolean escapes(MinecraftClient client, World schem, BlockPos feet, BlockPos pos) {
		if (true) {
			return true; // boxed-in check removed: place everything, wherever you stand
		}
		if (!walk || pos.getY() < feet.getY() - 1 || pos.getY() > feet.getY() + 1) {
			return true;
		}
		Grid g = currentGrid(client, schem);
		int i = g.index(feet);
		return i < 0 || g.out[i] || !hasOutside(g);
	}

	/** Normally only spots outside the build where nothing is going; when getting out, anywhere with room and floor. */
	private static boolean walkOk(Grid g, int idx, boolean escape) {
		return escape ? g.clear[idx] : g.stand[idx]; // inside the walls too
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
	/**
	 * Any snow (even one layer) on or next to the build: it hides the faces blocks get placed against, so it's
	 * shovelled away, also where the schematic wants air.
	 */
	private static boolean snowToClear(MinecraftClient client, World schem, BlockPos pos) {
		BlockState have = client.world.getBlockState(pos);
		if (!snowBreak || !isSnow(have) || isSnow(schem.getBlockState(pos)) || breakCounts.getOrDefault(pos, 0) >= 3) {
			return false;
		}
		if (curLayer != Integer.MIN_VALUE && Math.abs(pos.getY() - curLayer) > 1) {
			return false;
		}
		BlockPos[] near = {pos, pos.down(), pos.up(), pos.north(), pos.south(), pos.east(), pos.west(), pos.down().north(), pos.down().south(), pos.down().east(), pos.down().west()};
		for (BlockPos n : near) {
			BlockState w = schem.getBlockState(n);
			if (!w.isAir() && !isSnow(w) && inLayers(n)) {
				return true;
			}
		}
		return false;
	}

	/** Snow layers on the ground. */
	/** Shovel snow layers away (on) or leave them alone and place into / onto them (off, the default). */
	private static boolean snowBreak = false;

	private static boolean isSnow(BlockState s) {
		return s.getBlock() instanceof net.minecraft.block.SnowBlock;
	}

	/** Snow low enough to just walk over (up to 4 layers = half a block). */
	private static boolean lowSnow(BlockState s) {
		return isSnow(s) && s.get(net.minecraft.block.SnowBlock.LAYERS) <= 4;
	}

	private static boolean isWrong(BlockState have, BlockState want) {
		if (isSnow(have) && !snowBreak) {
			return false; // snow is left alone: a block goes straight into one layer of it
		}
		if (isSnow(have) && !want.isAir() && !isSnow(want) && want.getBlock().asItem() instanceof BlockItem) {
			return true; // snow where a block goes: shovel it away first (it hides the face to place against)
		}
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
		var bad = badSides.get(pos);
		if (!inLayers(pos) || breakCounts.getOrDefault(pos, 0) >= 3 + (bad == null ? 0 : bad.size())) {
			return false;
		}
		BlockState have = client.world.getBlockState(pos);
		return isWrong(have, schem.getBlockState(pos)) && have.getHardness(client.world, pos) >= 0;
	}

	/**
	 * The right block but facing the wrong way (a log standing up, stairs turned round, ...): fixed on any
	 * layer, as long as it can be placed back the right way once it's gone.
	 */
	private static boolean turnedWrong(MinecraftClient client, World schem, BlockPos pos) {
		BlockState have = client.world.getBlockState(pos);
		BlockState want = schem.getBlockState(pos);
		if (have.getBlock() != want.getBlock() || placementMatches(have, want) || isHalfSlabToDouble(have, want)) {
			return false;
		}
		if (misplaced.contains(pos)) {
			return true;
		}
		return canPlaceRight(client, pos.toImmutable(), want);
	}

	/** Is there a solid neighbour face that would give the wanted facing/axis (ignoring what's in the way)? */
	private static boolean canPlaceRight(MinecraftClient client, BlockPos pos, BlockState want) {
		ClientPlayerEntity p = client.player;
		Block block = want.getBlock();
		ItemStack stack = new ItemStack(block.asItem());
		float oldYaw = p.getYaw(), oldPitch = p.getPitch();
		var bad = badSides.get(pos);
		try {
			for (Direction d : Direction.values()) {
				BlockPos neighbor = pos.offset(d);
				BlockState ns = client.world.getBlockState(neighbor);
				if (ns.isReplaceable() || ns.isAir()) {
					continue;
				}
				Direction face = d.getOpposite();
				if (bad != null && bad.contains(face)) {
					continue;
				}
				// the upper or lower half of a side face matters for top slabs, upside-down stairs, top trapdoors
				for (double yo : face.getAxis() == Direction.Axis.Y ? new double[] {0.5} : new double[] {0.5, 0.8, 0.2}) {
					Vec3d hitVec = Vec3d.ofCenter(neighbor).add(face.getOffsetX() * 0.5, face.getOffsetY() * 0.5, face.getOffsetZ() * 0.5);
					if (face.getAxis() != Direction.Axis.Y) {
						hitVec = new Vec3d(hitVec.x, neighbor.getY() + yo, hitVec.z);
					}
					BlockHitResult hit = new BlockHitResult(hitVec, face, neighbor, false);
					for (float yaw : new float[] {0, 90, 180, -90}) {
						for (float pitch : new float[] {0, 60, -60}) {
							p.setYaw(yaw);
							p.setPitch(pitch);
							BlockState result = block.getPlacementState(new ItemPlacementContext(p, Hand.MAIN_HAND, stack, hit));
							if (result != null && placementMatches(result, want)) {
								return true;
							}
						}
					}
				}
			}
		} catch (Throwable t) {
			return false;
		} finally {
			p.setYaw(oldYaw);
			p.setPitch(oldPitch);
		}
		return false;
	}

	private static BlockPos nearestWrong(MinecraftClient client, World schem, int radius, long now, int onlyY) {
		BlockPos feet = client.player.getBlockPos();
		BlockPos best = null;
		double bd = Double.MAX_VALUE;
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int dx = -radius; dx <= radius; dx++) {
			for (int dz = -radius; dz <= radius; dz++) {
				for (int dy = -2; dy <= 4; dy++) {
					if (onlyY != Integer.MIN_VALUE) {
						if (dy != 0) {
							continue;
						}
						m.set(feet.getX() + dx, onlyY, feet.getZ() + dz);
					} else {
						m.set(feet.getX() + dx, feet.getY() + dy, feet.getZ() + dz);
					}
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
		net.minecraft.util.math.Box box = shapeBox(client, pos);
		for (Direction face : Direction.values()) {
			Vec3d normal = new Vec3d(face.getOffsetX(), face.getOffsetY(), face.getOffsetZ());
			if (eye.subtract(shapePoint(box, face, 0.5, 0.5)).dotProduct(normal) <= 0) {
				continue;
			}
			for (double u : grid) {
				for (double v : grid) {
					Vec3d pt = shapePoint(box, face, u, v);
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
		int to = hotbarSlotFor(p);
		client.setScreen(new InventoryScreen(p));
		client.interactionManager.clickSlot(p.playerScreenHandler.syncId, i, to, SlotActionType.SWAP, p);
		closeInventoryIn = 2;
		slotUsedAt[to] = System.nanoTime();
		KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(client.options.hotbarKeys[to].getBoundKeyTranslationKey()));
		return false;
	}

	/** Blocks the build needs around you right now: kept in the hotbar rather than swapped out. */
	private static final java.util.Set<Item> neededItems = new java.util.HashSet<>();
	/** When each hotbar slot was last used by the printer. */
	private static final long[] slotUsedAt = new long[9];

	/**
	 * The hotbar slot to bring an item from the inventory into: an empty one, else one holding something the
	 * build doesn't need here (used longest ago), else the one used longest ago. So two blocks used in turn
	 * both stay in the hotbar instead of being swapped back and forth through one slot.
	 */
	private static int hotbarSlotFor(ClientPlayerEntity p) {
		var inv = p.getInventory();
		for (int i = 0; i < 9; i++) {
			if (inv.getStack(i).isEmpty()) {
				return i;
			}
		}
		int best = -1;
		long bestAt = Long.MAX_VALUE;
		for (int pass = 0; pass < 2 && best < 0; pass++) {
			for (int k = 0; k < 9; k++) {
				int i = (swapSlot + k) % 9; // your chosen slot first when it's a tie
				ItemStack st = inv.getStack(i);
				if (pass == 0 && (neededItems.contains(st.getItem()) || st.isDamageable())) {
					continue; // a block needed here, or a tool: keep it
				}
				if (slotUsedAt[i] < bestAt) {
					bestAt = slotUsedAt[i];
					best = i;
				}
			}
		}
		return best < 0 ? swapSlot : best;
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
					if (eye.squaredDistanceTo(Vec3d.ofCenter(m)) > range * range) {
						continue;
					}
					boolean wrongHere = (m.getY() == curLayer || turnedWrong(client, schem, m)) && wrongToFix(client, schem, m);
					if (!wrongHere && !snowToClear(client, schem, m)) {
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
		Temp tmp = temps.get(breakPos);
		boolean tempHere = tmp != null && have.getBlock() == tmp.block();
		if (tmp != null && !tempHere) {
			temps.remove(breakPos);
		}
		if (!tempHere && !isWrong(have, schem.getBlockState(breakPos)) && !(isSnow(have) && !isSnow(schem.getBlockState(breakPos)))) {
			misplaced.remove(breakPos);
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
					inv.setSelectedSlot(i); // the click below sends the new slot to the server first
				}
				slotUsedAt[i] = System.nanoTime();
				return true;
			}
		}
		for (int i = 9; i < 36; i++) {
			if (inv.getStack(i).isOf(item)) {
				// servers can ignore inventory clicks while it's closed: open it for a moment
				int to = hotbarSlotFor(p);
				client.setScreen(new InventoryScreen(p));
				client.interactionManager.clickSlot(p.playerScreenHandler.syncId, i, to, SlotActionType.SWAP, p);
				closeInventoryIn = 2;
				slotUsedAt[to] = System.nanoTime();
				KeyBinding.onKeyPressed(InputUtil.fromTranslationKey(client.options.hotbarKeys[to].getBoundKeyTranslationKey()));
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
		var bad = badSides.get(pos);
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
				if (bad != null && bad.contains(face)) {
					continue; // the server placed it the wrong way when we clicked this face before
				}
				Vec3d normal = new Vec3d(face.getOffsetX(), face.getOffsetY(), face.getOffsetZ());
				// the neighbour's real outline: snow layers, slabs, carpets, ... aren't full blocks
				net.minecraft.util.math.Box nbox = shapeBox(client, neighbor);
				Vec3d faceCenter = shapePoint(nbox, face, 0.5, 0.5);
				if (eye.subtract(faceCenter).dotProduct(normal) <= 0) {
					continue; // that face points away from you: you couldn't click it
				}
				for (double u : grid) {
					for (double v : grid) {
						Vec3d hitVec = shapePoint(nbox, face, u, v);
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
				if (bad != null && bad.contains(face)) {
					continue;
				}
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

	/**
	 * The block's real outline in the world (a snow layer is only 2/16 high, a slab half a block), so aiming at it
	 * from above hits the snow and not the air over it. A full block if it has no outline.
	 */
	private static net.minecraft.util.math.Box shapeBox(MinecraftClient client, BlockPos pos) {
		try {
			var shape = client.world.getBlockState(pos).getOutlineShape(client.world, pos);
			if (!shape.isEmpty()) {
				return shape.getBoundingBox().offset(pos);
			}
		} catch (Throwable ignored) {
		}
		return new net.minecraft.util.math.Box(pos);
	}

	/** A point on a face of that outline: u and v (0-1) across the face. */
	private static Vec3d shapePoint(net.minecraft.util.math.Box b, Direction face, double u, double v) {
		double x = b.minX + (b.maxX - b.minX) * u;
		double y = b.minY + (b.maxY - b.minY) * v;
		return switch (face) {
			case UP -> new Vec3d(x, b.maxY, b.minZ + (b.maxZ - b.minZ) * v);
			case DOWN -> new Vec3d(x, b.minY, b.minZ + (b.maxZ - b.minZ) * v);
			case NORTH -> new Vec3d(x, y, b.minZ);
			case SOUTH -> new Vec3d(x, y, b.maxZ);
			case WEST -> new Vec3d(b.minX, y, b.minZ + (b.maxZ - b.minZ) * u);
			case EAST -> new Vec3d(b.maxX, y, b.minZ + (b.maxZ - b.minZ) * u);
		};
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
