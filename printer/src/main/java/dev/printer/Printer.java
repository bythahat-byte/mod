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
							": %.1f blocks/s, reach %.1f. /printer on | off | speed <blocks/s> | range <blocks>", perSecond, range)).formatted(Formatting.GOLD));
					return 1;
				})
				.then(literal("on").executes(ctx -> setEnabled(true)))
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
		if (closeInventoryIn >= 0 && --closeInventoryIn < 0 && client.player != null && client.currentScreen instanceof InventoryScreen) {
			client.player.closeHandledScreen();
		}
		if (!enabled || client.player == null || client.world == null || client.interactionManager == null) {
			return;
		}
		if (client.currentScreen != null) {
			return; // never place while a menu is open
		}
		budget = Math.min(budget + perSecond / 20.0, 2);
		if (budget < 1) {
			return;
		}
		World schem = schematicWorld();
		if (schem == null) {
			return;
		}
		if (placeOne(client, schem)) {
			budget -= 1;
		}
	}

	/** Finds the nearest missing block within reach and places it. True if something was placed. */
	private static boolean placeOne(MinecraftClient client, World schem) {
		ClientPlayerEntity p = client.player;
		Vec3d eye = p.getEyePos();
		int r = (int) Math.ceil(range);
		BlockPos center = BlockPos.ofFloored(eye);
		BlockPos best = null;
		BlockState bestState = null;
		double bestDist = Double.MAX_VALUE;
		BlockPos.Mutable m = new BlockPos.Mutable();
		for (int dx = -r; dx <= r; dx++) {
			for (int dy = -r; dy <= r; dy++) {
				for (int dz = -r; dz <= r; dz++) {
					m.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
					double d = eye.squaredDistanceTo(Vec3d.ofCenter(m));
					if (d > range * range || d >= bestDist) {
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
					if (p.getBoundingBox().intersects(new net.minecraft.util.math.Box(m)) && !isHalfSlabToDouble(have, want)) {
						continue; // would place it inside yourself
					}
					best = m.toImmutable();
					bestState = want;
					bestDist = d;
				}
			}
		}
		if (best == null) {
			return false;
		}
		Item item = bestState.getBlock().asItem();
		if (!(item instanceof BlockItem)) {
			return false;
		}
		if (!holdItem(client, item)) {
			return false;
		}
		Placement how = findPlacement(client, best, bestState);
		if (how == null) {
			return false;
		}
		// face the right way (tell the server first), click, then look back
		float oldYaw = p.getYaw(), oldPitch = p.getPitch();
		client.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(how.yaw, how.pitch, p.isOnGround(), p.horizontalCollision));
		p.setYaw(how.yaw);
		p.setPitch(how.pitch);
		client.interactionManager.interactBlock(p, Hand.MAIN_HAND, how.hit);
		p.swingHand(Hand.MAIN_HAND);
		p.setYaw(oldYaw);
		p.setPitch(oldPitch);
		return true;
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
