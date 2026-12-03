package dev.ballistics;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ExperienceOrbEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * Ballista trajectory: draws the arc a bolt will fly (a thin line only you can see) and where it lands.
 *
 * The server's ballista is a plugin, so its bolt speed, drop and drag aren't known up front: the mod watches the
 * bolts you fire (anything that flies off from right next to you, roughly where you're looking) and fits those
 * numbers from how they actually move. One shot is enough; every shot refines it. Each kind of projectile gets its
 * own numbers, and the last one you fired is used for the preview.
 */
public final class Ballistics implements ClientModInitializer {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** How one kind of projectile flies, per tick: move by v, then v = v * drag - (0, gravity, 0). */
	public static final class Model {
		double speed = 3.0, gravity = 0.05, drag = 0.99;
		/** Launch direction compared to where you look (degrees), and where it starts compared to your eyes (forward/right/up). */
		double yawOffset, pitchOffset, fwd, right, up;
		int shots;
	}

	public static final class Config {
		boolean enabled = true;
		/** Show it all the time, not just while riding (mounted on a ballista) or holding a bolt. */
		boolean always;
		String last;
		Map<String, Model> models = new TreeMap<>();
		Double targetX, targetY, targetZ;
	}

	private static Config config = new Config();
	private static Path configFile;
	private static KeyBinding toggleKey;

	// --------------------------------------------------------------- shot tracking
	private static final class Track {
		final Entity e;
		final String type;
		final List<Vec3d> pts = new ArrayList<>();
		final Vec3d eye;
		final float yaw, pitch;
		int still;

		Track(Entity e, String type, Vec3d eye, float yaw, float pitch) {
			this.e = e;
			this.type = type;
			this.eye = eye;
			this.yaw = yaw;
			this.pitch = pitch;
		}
	}

	private static final Set<Integer> seen = new HashSet<>();
	private static final Map<Integer, Track> tracks = new HashMap<>();
	private static ClientWorld lastWorld;
	private static Vec3d prevEye;
	private static float prevYaw, prevPitch;
	private static boolean prevActive;
	private static int tickCount;

	// --------------------------------------------------------------- preview
	private static final List<Vec3d> arc = new ArrayList<>();
	private static Vec3d impact;
	private static int flightTicks;
	private static boolean showing;

	@Override
	public void onInitializeClient() {
		configFile = FabricLoader.getInstance().getConfigDir().resolve("ballistics.json");
		load();
		KeyBinding.Category category = KeyBinding.Category.create(Identifier.of("ballistics", "main"));
		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.ballistics.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN, category));
		ClientTickEvents.END_CLIENT_TICK.register(Ballistics::tick);
		WorldRenderEvents.AFTER_ENTITIES.register(Ballistics::render);
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(literal("ballista")
				.executes(ctx -> info(ctx.getSource()))
				.then(literal("on").executes(ctx -> { config.enabled = true; save(); return info(ctx.getSource()); }))
				.then(literal("off").executes(ctx -> { config.enabled = false; save(); return info(ctx.getSource()); }))
				.then(literal("always")
						.then(literal("on").executes(ctx -> { config.always = true; save(); return info(ctx.getSource()); }))
						.then(literal("off").executes(ctx -> { config.always = false; save(); return info(ctx.getSource()); })))
				.then(literal("reset").executes(ctx -> {
					config.models.clear();
					config.last = null;
					save();
					ctx.getSource().sendFeedback(Text.literal("Ballista: forgot every learned shot. Fire one to learn again.").formatted(Formatting.YELLOW));
					return 1;
				}))
				.then(literal("target")
						.then(literal("clear").executes(ctx -> {
							config.targetX = config.targetY = config.targetZ = null;
							save();
							ctx.getSource().sendFeedback(Text.literal("Ballista: target cleared").formatted(Formatting.YELLOW));
							return 1;
						}))
						.then(literal("here").executes(ctx -> targetLook(ctx.getSource())))
						.then(argument("x", DoubleArgumentType.doubleArg()).then(argument("y", DoubleArgumentType.doubleArg()).then(argument("z", DoubleArgumentType.doubleArg())
								.executes(ctx -> {
									config.targetX = DoubleArgumentType.getDouble(ctx, "x");
									config.targetY = DoubleArgumentType.getDouble(ctx, "y");
									config.targetZ = DoubleArgumentType.getDouble(ctx, "z");
									save();
									ctx.getSource().sendFeedback(Text.literal(String.format(Locale.ROOT, "Ballista: target set to %.1f %.1f %.1f",
											config.targetX, config.targetY, config.targetZ)).formatted(Formatting.GREEN));
									return 1;
								})))))));
	}

	private static int targetLook(FabricClientCommandSource src) {
		MinecraftClient client = MinecraftClient.getInstance();
		ClientPlayerEntity p = client.player;
		Vec3d eye = p.getEyePos();
		Vec3d end = eye.add(p.getRotationVec(1.0f).multiply(600));
		BlockHitResult hit = client.world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
		if (hit.getType() != HitResult.Type.BLOCK) {
			src.sendError(Text.literal("Not looking at a block (within 600 blocks, and loaded)"));
			return 0;
		}
		Vec3d t = hit.getPos();
		config.targetX = t.x;
		config.targetY = t.y;
		config.targetZ = t.z;
		save();
		src.sendFeedback(Text.literal(String.format(Locale.ROOT, "Ballista: target set to the block you're looking at (%.0f %.0f %.0f, %.0f blocks away)",
				t.x, t.y, t.z, eye.distanceTo(t))).formatted(Formatting.GREEN));
		return 1;
	}

	private static int info(FabricClientCommandSource src) {
		src.sendFeedback(Text.literal("Ballista trajectory: " + (config.enabled ? "on" : "off")
				+ (config.always ? " (always shown)" : " (shown while mounted or holding a bolt)")).formatted(Formatting.GOLD));
		if (config.models.isEmpty()) {
			src.sendFeedback(Text.literal("  Nothing learned yet: mount a ballista and fire one bolt.").formatted(Formatting.GRAY));
		}
		for (Map.Entry<String, Model> e : config.models.entrySet()) {
			Model m = e.getValue();
			src.sendFeedback(Text.literal(String.format(Locale.ROOT, "  %s%s: %.2f blocks/tick, drop %.4f, drag %.4f, aim offset %.1f / %.1f deg, %d shots",
					e.getKey(), e.getKey().equals(config.last) ? " (in use)" : "", m.speed, m.gravity, m.drag, m.yawOffset, m.pitchOffset, m.shots))
					.formatted(Formatting.WHITE));
		}
		src.sendFeedback(Text.literal("  /ballista on | off | always on|off | target <x y z> | target here | target clear | reset").formatted(Formatting.DARK_GRAY));
		return 1;
	}

	// ================================================================ tick

	private static boolean active(ClientPlayerEntity p) {
		if (!config.enabled) {
			return false;
		}
		if (config.always || p.hasVehicle()) {
			return true;
		}
		ItemStack s = p.getMainHandStack();
		String name = s.isEmpty() ? "" : s.getName().getString().toLowerCase(Locale.ROOT);
		return name.contains("bolt") || name.contains("ballista");
	}

	private static void tick(MinecraftClient client) {
		while (toggleKey.wasPressed()) {
			config.enabled = !config.enabled;
			save();
			if (client.player != null) {
				client.player.sendMessage(Text.literal("Ballista trajectory " + (config.enabled ? "on" : "off"))
						.formatted(config.enabled ? Formatting.GREEN : Formatting.RED), true);
			}
		}
		ClientPlayerEntity p = client.player;
		ClientWorld w = client.world;
		if (p == null || w == null) {
			lastWorld = null;
			tracks.clear();
			seen.clear();
			return;
		}
		tickCount++;
		if (w != lastWorld) {
			// a new world: everything already there isn't a shot of yours
			lastWorld = w;
			seen.clear();
			tracks.clear();
			for (Entity e : w.getEntities()) {
				seen.add(e.getId());
			}
			prevEye = p.getEyePos();
			prevYaw = p.getYaw();
			prevPitch = p.getPitch();
			return;
		}
		watchShots(w, p);
		boolean act = active(p);
		showing = act;
		if (act) {
			preview(client, p);
		}
		prevActive = act;
		prevEye = p.getEyePos();
		prevYaw = p.getYaw();
		prevPitch = p.getPitch();
	}

	// ================================================================ learning from real shots

	private static boolean candidate(Entity e, ClientPlayerEntity p) {
		if (e == p || e instanceof PlayerEntity || e instanceof ItemEntity || e instanceof ExperienceOrbEntity) {
			return false;
		}
		if (e instanceof LivingEntity && !(e instanceof ArmorStandEntity)) {
			return false; // mobs aren't bolts (armor stands can be: plugins use them as models)
		}
		return e != p.getVehicle();
	}

	private static void watchShots(ClientWorld w, ClientPlayerEntity p) {
		for (Entity e : w.getEntities()) {
			int id = e.getId();
			if (!seen.add(id)) {
				continue;
			}
			if (!prevActive || !candidate(e, p)) {
				continue;
			}
			Vec3d pos = new Vec3d(e.getX(), e.getY(), e.getZ());
			if (pos.distanceTo(prevEye) > 8) {
				continue;
			}
			String type = net.minecraft.registry.Registries.ENTITY_TYPE.getId(e.getType()).toString();
			Track t = new Track(e, type, prevEye, prevYaw, prevPitch);
			t.pts.add(pos);
			tracks.put(id, t);
		}
		Iterator<Map.Entry<Integer, Track>> it = tracks.entrySet().iterator();
		while (it.hasNext()) {
			Track t = it.next().getValue();
			boolean gone = t.e.isRemoved();
			if (!gone) {
				Vec3d pos = new Vec3d(t.e.getX(), t.e.getY(), t.e.getZ());
				Vec3d last = t.pts.get(t.pts.size() - 1);
				t.still = pos.squaredDistanceTo(last) < 0.0025 ? t.still + 1 : 0;
				t.pts.add(pos);
			}
			if (gone || t.still >= 3 || t.pts.size() > 400) {
				it.remove();
				learn(t);
			}
		}
	}

	/** Fits speed, drop and drag to one shot's path, and how it leaves compared to where you were looking. */
	private static void learn(Track t) {
		List<Vec3d> pts = t.pts;
		// velocities between ticks, cut off where it hits something (sudden slow-down or stop)
		List<Vec3d> v = new ArrayList<>();
		for (int i = 0; i + 1 < pts.size(); i++) {
			Vec3d d = pts.get(i + 1).subtract(pts.get(i));
			if (!v.isEmpty()) {
				Vec3d prev = v.get(v.size() - 1);
				double hp = Math.hypot(prev.x, prev.z), hd = Math.hypot(d.x, d.z);
				if (d.lengthSquared() < 0.0025 || (hp > 0.2 && hd < hp * 0.6) || prev.dotProduct(d) < 0) {
					break; // hit something
				}
			}
			v.add(d);
		}
		if (v.size() < 5 || v.get(0).length() < 0.5) {
			return; // too short, or too slow to be a bolt
		}
		Vec3d v0 = v.get(0);
		float launchYaw = (float) (Math.toDegrees(Math.atan2(v0.z, v0.x)) - 90.0);
		float launchPitch = (float) -Math.toDegrees(Math.atan2(v0.y, Math.hypot(v0.x, v0.z)));
		double dyaw = MathHelper.wrapDegrees(launchYaw - t.yaw), dpitch = launchPitch - t.pitch;
		if (Math.abs(dyaw) > 30 || Math.abs(dpitch) > 30) {
			return; // not where you were aiming: somebody else's shot
		}
		double num = 0, den = 0;
		for (int i = 0; i + 1 < v.size(); i++) {
			Vec3d a = v.get(i), b = v.get(i + 1);
			num += a.x * b.x + a.z * b.z;
			den += a.x * a.x + a.z * a.z;
		}
		double drag = den > 1e-9 ? MathHelper.clamp(num / den, 0.8, 1.0) : 1.0;
		double g = 0;
		for (int i = 0; i + 1 < v.size(); i++) {
			g += drag * v.get(i).y - v.get(i + 1).y;
		}
		g /= (v.size() - 1);
		// where it started, compared to your eyes (stepped back to within 4 blocks if first seen a bit later)
		Vec3d start = pts.get(0);
		for (int k = 0; k < 4 && start.distanceTo(t.eye) > 4; k++) {
			start = start.subtract(v0);
		}
		Vec3d rel = start.subtract(t.eye);
		double yr = Math.toRadians(t.yaw);
		double fx = -Math.sin(yr), fz = Math.cos(yr);
		double fwd = rel.x * fx + rel.z * fz, right = -(rel.x * fz - rel.z * fx), up = rel.y;
		if (right != right) {
			right = 0;
		}

		Model m = config.models.computeIfAbsent(t.type, k -> new Model());
		double wNew = 1.0 / Math.min(m.shots + 1, 8); // running average, the last few shots count most
		if (m.shots == 0) {
			wNew = 1;
		}
		m.speed += (v0.length() - m.speed) * wNew;
		m.gravity += (g - m.gravity) * wNew;
		m.drag += (drag - m.drag) * wNew;
		m.yawOffset += (dyaw - m.yawOffset) * wNew;
		m.pitchOffset += (dpitch - m.pitchOffset) * wNew;
		m.fwd += (fwd - m.fwd) * wNew;
		m.right += (right - m.right) * wNew;
		m.up += (up - m.up) * wNew;
		m.shots++;
		boolean first = !t.type.equals(config.last) && m.shots == 1;
		config.last = t.type;
		save();
		ClientPlayerEntity p = MinecraftClient.getInstance().player;
		if (p != null) {
			p.sendMessage(Text.literal(String.format(Locale.ROOT, "Ballista: %s shot %d (%s): %.2f blocks/tick, drop %.3f, drag %.3f",
					first ? "learned from" : "refined with", m.shots, shortName(t.type), m.speed, m.gravity, m.drag)).formatted(Formatting.AQUA), false);
		}
	}

	private static String shortName(String type) {
		int i = type.indexOf(':');
		return i >= 0 ? type.substring(i + 1) : type;
	}

	// ================================================================ preview

	private static Model model() {
		Model m = config.last != null ? config.models.get(config.last) : null;
		return m != null ? m : new Model();
	}

	private static Vec3d origin(Model m, Vec3d eye, float yaw) {
		double yr = Math.toRadians(yaw);
		double fx = -Math.sin(yr), fz = Math.cos(yr);
		// right of the facing direction is (-fz, fx)
		return eye.add(fx * m.fwd - fz * m.right, m.up, fz * m.fwd + fx * m.right);
	}

	private static Vec3d launch(Model m, float yaw, float pitch) {
		double y = Math.toRadians(yaw + m.yawOffset), pt = Math.toRadians(pitch + m.pitchOffset);
		return new Vec3d(-Math.sin(y) * Math.cos(pt), -Math.sin(pt), Math.cos(y) * Math.cos(pt)).multiply(m.speed);
	}

	/** Flies a bolt tick by tick until it hits a block (or 30 s). Fills arc and impact. */
	private static void simulate(ClientWorld w, Entity viewer, Model m, Vec3d pos, Vec3d vel) {
		arc.clear();
		impact = null;
		flightTicks = 0;
		arc.add(pos);
		for (int i = 0; i < 600; i++) {
			Vec3d next = pos.add(vel);
			BlockHitResult hit = w.raycast(new RaycastContext(pos, next, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.ANY, viewer));
			if (hit.getType() == HitResult.Type.BLOCK) {
				impact = hit.getPos();
				arc.add(impact);
				flightTicks = i + 1;
				return;
			}
			pos = next;
			vel = vel.multiply(m.drag).add(0, -m.gravity, 0);
			arc.add(pos);
			if (pos.y < w.getBottomY() - 16) {
				break;
			}
		}
		flightTicks = 600;
	}

	/** Draws the arc as one thin solid line, worked out again every frame so it follows your aim smoothly. */
	private static void render(WorldRenderContext ctx) {
		MinecraftClient client = MinecraftClient.getInstance();
		ClientPlayerEntity p = client.player;
		if (!showing || p == null || client.world == null || !config.enabled) {
			return;
		}
		VertexConsumerProvider vcp = ctx.consumers();
		if (vcp == null) {
			return;
		}
		Vec3d cam = ctx.worldState().cameraRenderState.pos;
		Model m = model();
		Vec3d eye = client.options.getPerspective().isFirstPerson() ? cam : p.getEyePos();
		float yaw = p.getYaw(), pitch = p.getPitch();
		simulate(client.world, p, m, origin(m, eye, yaw), launch(m, yaw, pitch));
		if (arc.size() < 2) {
			return;
		}
		boolean learned = config.last != null && config.models.containsKey(config.last);
		int color = learned ? 0xFFFF4040 : 0xFFFFAA00;
		RenderLayer layer = RenderLayers.lines();
		VertexConsumer vc = vcp.getBuffer(layer);
		MatrixStack ms = ctx.matrices();
		ms.push();
		MatrixStack.Entry e = ms.peek();
		for (int i = 1; i < arc.size(); i++) {
			Vec3d a = arc.get(i - 1), b = arc.get(i);
			// don't start the line right in your face
			if (b.distanceTo(eye) < 2.0) {
				continue;
			}
			if (a.distanceTo(eye) < 2.0) {
				a = a.add(b.subtract(a).multiply(0.5));
			}
			line(vc, e, cam, a, b, color);
		}
		if (impact != null) {
			// a small square on the landing spot
			double r = 0.6, y = impact.y + 0.05;
			Vec3d c1 = new Vec3d(impact.x - r, y, impact.z - r), c2 = new Vec3d(impact.x + r, y, impact.z - r);
			Vec3d c3 = new Vec3d(impact.x + r, y, impact.z + r), c4 = new Vec3d(impact.x - r, y, impact.z + r);
			int g = 0xFF40FF40;
			line(vc, e, cam, c1, c2, g);
			line(vc, e, cam, c2, c3, g);
			line(vc, e, cam, c3, c4, g);
			line(vc, e, cam, c4, c1, g);
		}
		ms.pop();
		if (vcp instanceof VertexConsumerProvider.Immediate imm) {
			imm.draw(layer);
		}
	}

	private static void line(VertexConsumer vc, MatrixStack.Entry e, Vec3d cam, Vec3d a, Vec3d b, int argb) {
		Vec3d d = b.subtract(a);
		double len = d.length();
		if (len < 1e-6) {
			return;
		}
		float nx = (float) (d.x / len), ny = (float) (d.y / len), nz = (float) (d.z / len);
		vc.vertex(e, (float) (a.x - cam.x), (float) (a.y - cam.y), (float) (a.z - cam.z)).color(argb).normal(e, nx, ny, nz).lineWidth(2.5f);
		vc.vertex(e, (float) (b.x - cam.x), (float) (b.y - cam.y), (float) (b.z - cam.z)).color(argb).normal(e, nx, ny, nz).lineWidth(2.5f);
	}

	private static void preview(MinecraftClient client, ClientPlayerEntity p) {
		ClientWorld w = client.world;
		Model m = model();
		Vec3d eye = p.getEyePos();
		float yaw = p.getYaw(), pitch = p.getPitch();
		Vec3d start = origin(m, eye, yaw);
		simulate(w, p, m, start, launch(m, yaw, pitch));

		// numbers on the action bar
		if (tickCount % 5 == 0) {
			StringBuilder sb = new StringBuilder("Ballista: ");
			if (config.last == null || !config.models.containsKey(config.last)) {
				sb.append("not learned yet, fire one bolt (guessing) | ");
			}
			if (impact != null) {
				sb.append(String.format(Locale.ROOT, "lands %.0f blocks away at %.0f %.0f %.0f, %.1fs",
						Math.hypot(impact.x - eye.x, impact.z - eye.z), impact.x, impact.y, impact.z, flightTicks / 20.0));
			} else {
				sb.append("no landing spot in range");
			}
			if (config.targetX != null) {
				sb.append(" | ").append(aimHint(m, eye, yaw, pitch));
			}
			p.sendMessage(Text.literal(sb.toString()).formatted(Formatting.GOLD), true);
		}
	}

	/** Where to aim to hit the target: yaw and pitch, and how far off you are now. */
	private static String aimHint(Model m, Vec3d eye, float yaw, float pitch) {
		Vec3d t = new Vec3d(config.targetX, config.targetY, config.targetZ);
		// yaw: straight at it (minus the bolt's sideways offset)
		Vec3d o = origin(m, eye, yaw);
		float wantYaw = (float) (Math.toDegrees(Math.atan2(t.z - o.z, t.x - o.x)) - 90.0 - m.yawOffset);
		double dist = Math.hypot(t.x - o.x, t.z - o.z);
		// pitch: the flattest arc that reaches it
		Float wantPitch = null;
		double prevR = Double.NaN;
		for (int up = -60; up <= 85; up++) {
			double r = reachAt(m, o, up, t.y);
			if (!Double.isNaN(prevR) && !Double.isNaN(r) && prevR < dist && r >= dist) {
				double lo = up - 1, hi = up;
				for (int k = 0; k < 25; k++) {
					double mid = (lo + hi) / 2;
					double rm = reachAt(m, o, mid, t.y);
					if (!Double.isNaN(rm) && rm >= dist) {
						hi = mid;
					} else {
						lo = mid;
					}
				}
				wantPitch = (float) (-hi - m.pitchOffset);
				break;
			}
			prevR = r;
		}
		float dYaw = MathHelper.wrapDegrees(wantYaw - yaw);
		String yawPart = String.format(Locale.ROOT, "%s %.1f°", dYaw > 0 ? "right" : "left", Math.abs(dYaw));
		if (Math.abs(dYaw) < 0.3f) {
			yawPart = "yaw ok";
		}
		if (wantPitch == null) {
			return String.format(Locale.ROOT, "target %.0f blocks: out of range", dist);
		}
		float dPitch = wantPitch - pitch;
		String pitchPart = Math.abs(dPitch) < 0.3f ? "pitch ok" : String.format(Locale.ROOT, "%s %.1f°", dPitch < 0 ? "up" : "down", Math.abs(dPitch));
		return String.format(Locale.ROOT, "target %.0f blocks: aim yaw %.1f pitch %.1f (%s, %s)", dist, wantYaw, wantPitch, yawPart, pitchPart);
	}

	/** How far (horizontally) a shot at {@code elevation} degrees up gets before it comes down to height {@code y}. NaN if it never gets up there. */
	private static double reachAt(Model m, Vec3d o, double elevation, double y) {
		double e = Math.toRadians(elevation);
		double h = 0, py = o.y, vh = Math.cos(e) * m.speed, vy = Math.sin(e) * m.speed;
		boolean wasAbove = py >= y;
		for (int i = 0; i < 1200; i++) {
			double ny = py + vy, nh = h + vh;
			if (ny >= y) {
				wasAbove = true;
			}
			if (wasAbove && vy < 0 && ny < y) {
				double f = (py - y) / (py - ny);
				return h + (nh - h) * f;
			}
			h = nh;
			py = ny;
			vh *= m.drag;
			vy = vy * m.drag - m.gravity;
			if (vy < 0 && py < y && !wasAbove) {
				return Double.NaN;
			}
		}
		return Double.NaN;
	}

	// ================================================================ config

	private static void load() {
		try {
			if (Files.exists(configFile)) {
				Config c = GSON.fromJson(Files.readString(configFile), Config.class);
				if (c != null) {
					config = c;
					if (config.models == null) {
						config.models = new TreeMap<>();
					}
				}
			}
		} catch (Exception e) {
			org.slf4j.LoggerFactory.getLogger("ballistics").warn("Couldn't read {}", configFile, e);
		}
	}

	private static void save() {
		try {
			Files.writeString(configFile, GSON.toJson(config));
		} catch (Exception e) {
			org.slf4j.LoggerFactory.getLogger("ballistics").warn("Couldn't save {}", configFile, e);
		}
	}
}
