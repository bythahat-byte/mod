package dev.namecraft;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * Name Craft: a recipe list beside the crafting table (and the 2x2 grid in your inventory).
 *
 * The server's custom items are all sticks (or other plain items) with their own names, so the vanilla recipe
 * book can't lay them out. Instead you put a recipe in the grid by hand once and press "Save grid": the mod
 * remembers which named item goes in which cell. After that one click lays the items out for you (shift-click:
 * as many as you have materials for) and takes the result.
 *
 * Items are matched by their shown name; plain vanilla items with no custom name are matched by item ID.
 */
public final class NameCraft implements ClientModInitializer {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().serializeNulls().create();

	public static final class Recipe {
		String name;
		/** 9 cells, row by row (top-left first). Each is an item name, a plain item ID like minecraft:stick, or null for empty. */
		List<String> grid = new ArrayList<>(Arrays.asList(new String[9]));
		String result;
		int resultCount = 1;
	}

	public static final class Config {
		/** Inventory clicks per game tick (20 ticks a second). Lower is slower but gentler on anti-cheat. */
		int clicksPerTick = 6;
		List<Recipe> recipes = new ArrayList<>();
	}

	private static Config config = new Config();
	private static Path configFile;

	// ===================================================================== item names

	/** How a stack is written in a recipe: its shown name, or its item ID if it just has the plain vanilla name. */
	static String keyOf(ItemStack s) {
		if (s == null || s.isEmpty()) {
			return null;
		}
		String name = s.getName().getString().trim();
		String plain = s.getItem().getDefaultStack().getName().getString().trim();
		if (name.equals(plain)) {
			return Registries.ITEM.getId(s.getItem()).toString();
		}
		return name;
	}

	static boolean matches(ItemStack s, String key) {
		if (s == null || s.isEmpty() || key == null) {
			return false;
		}
		String k = keyOf(s);
		return k != null && k.equalsIgnoreCase(key);
	}

	// ===================================================================== which screen

	/** The crafting grid of the open screen: slot ids of the grid cells, its width, and where the inventory slots are. */
	static final class Layout {
		final int width;
		final int[] grid;
		final int invFrom, invTo; // inclusive

		Layout(int width, int[] grid, int invFrom, int invTo) {
			this.width = width;
			this.grid = grid;
			this.invFrom = invFrom;
			this.invTo = invTo;
		}
	}

	static Layout layout(ScreenHandler h) {
		if (h instanceof CraftingScreenHandler) {
			return new Layout(3, new int[]{1, 2, 3, 4, 5, 6, 7, 8, 9}, 10, 45);
		}
		if (h instanceof PlayerScreenHandler) {
			return new Layout(2, new int[]{1, 2, 3, 4}, 9, 44);
		}
		return null;
	}

	/** The recipe's used area, as {rows, cols} after moving it to the top-left. */
	static int[] size(Recipe r) {
		int rows = 0, cols = 0;
		for (int i = 0; i < 9; i++) {
			if (r.grid.get(i) != null) {
				rows = Math.max(rows, i / 3 + 1);
				cols = Math.max(cols, i % 3 + 1);
			}
		}
		return new int[]{rows, cols};
	}

	static boolean fits(Recipe r, Layout l) {
		int[] sz = size(r);
		return sz[0] <= l.width && sz[1] <= l.width;
	}

	/** Grid slot id for recipe cell i, or -1 if it doesn't fit. */
	static int slotFor(Layout l, int i) {
		int row = i / 3, col = i % 3;
		if (row >= l.width || col >= l.width) {
			return -1;
		}
		return l.grid[row * l.width + col];
	}

	// ===================================================================== counting

	static int available(ScreenHandler h, Layout l, String key) {
		int n = 0;
		for (int s = l.invFrom; s <= l.invTo && s < h.slots.size(); s++) {
			ItemStack st = h.getSlot(s).getStack();
			if (matches(st, key)) {
				n += st.getCount();
			}
		}
		return n;
	}

	static Map<String, Integer> needs(Recipe r) {
		Map<String, Integer> need = new LinkedHashMap<>();
		for (String k : r.grid) {
			if (k != null) {
				need.merge(k.toLowerCase(Locale.ROOT), 1, Integer::sum);
			}
		}
		return need;
	}

	static String original(Recipe r, String lower) {
		for (String k : r.grid) {
			if (k != null && k.toLowerCase(Locale.ROOT).equals(lower)) {
				return k;
			}
		}
		return lower;
	}

	/** How many times you could craft it from what's in your inventory. */
	static int maxCrafts(ScreenHandler h, Layout l, Recipe r) {
		int best = Integer.MAX_VALUE;
		for (Map.Entry<String, Integer> e : needs(r).entrySet()) {
			best = Math.min(best, available(h, l, e.getKey()) / e.getValue());
		}
		return best == Integer.MAX_VALUE ? 0 : best;
	}

	/** Most of one ingredient a single cell can hold (its stack size). */
	static int stackLimit(ScreenHandler h, Layout l, Recipe r) {
		int lim = 64;
		for (String key : needs(r).keySet()) {
			for (int s = l.invFrom; s <= l.invTo && s < h.slots.size(); s++) {
				ItemStack st = h.getSlot(s).getStack();
				if (matches(st, key)) {
					lim = Math.min(lim, st.getMaxCount());
					break;
				}
			}
		}
		return lim;
	}

	static String missing(ScreenHandler h, Layout l, Recipe r) {
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, Integer> e : needs(r).entrySet()) {
			int have = available(h, l, e.getKey());
			if (have < e.getValue()) {
				if (sb.length() > 0) {
					sb.append(", ");
				}
				sb.append(e.getValue() - have).append("x ").append(original(r, e.getKey()));
			}
		}
		return sb.toString();
	}

	// ===================================================================== crafting job

	private enum Phase { CLEAR, FILL, WAIT, TAKE, SETTLE }

	private static final class Job {
		final Recipe recipe;
		final int syncId;
		int remaining; // crafts still wanted
		int crafted;
		int batch; // crafts per fill (items per cell)
		Phase phase = Phase.CLEAR;
		int waited;
		int src = -1; // inventory slot the cursor stack came from

		Job(Recipe recipe, int syncId, int count) {
			this.recipe = recipe;
			this.syncId = syncId;
			this.remaining = count;
		}
	}

	private static Job job;
	/** A craft asked for with /namecraft make, started the next time a crafting table opens. */
	private static Recipe pendingRecipe;
	private static int pendingCount;
	private static String status = "";
	private static int statusTicks;

	static void say(String msg, Formatting f) {
		status = msg;
		statusTicks = 100;
		MinecraftClient c = MinecraftClient.getInstance();
		if (c.player != null && c.currentScreen == null) {
			c.player.sendMessage(Text.literal("[Name Craft] " + msg).formatted(f), false);
		}
	}

	static void start(Recipe r, int count) {
		MinecraftClient c = MinecraftClient.getInstance();
		if (!(c.currentScreen instanceof HandledScreen<?> hs)) {
			return;
		}
		ScreenHandler h = hs.getScreenHandler();
		Layout l = layout(h);
		if (l == null) {
			return;
		}
		if (!fits(r, l)) {
			say(r.name + " needs a crafting table (3x3)", Formatting.RED);
			return;
		}
		if (maxCrafts(h, l, r) < 1) {
			say("Missing for " + r.name + ": " + missing(h, l, r), Formatting.RED);
			return;
		}
		job = new Job(r, h.syncId, count);
		say("Crafting " + r.name + "...", Formatting.YELLOW);
	}

	private static void click(MinecraftClient c, ScreenHandler h, int slot, int button, SlotActionType type) {
		c.interactionManager.clickSlot(h.syncId, slot, button, type, c.player);
	}

	/** Puts whatever is on the cursor back into the inventory. Returns false if there's nowhere to put it. */
	private static boolean stowCursor(MinecraftClient c, ScreenHandler h, Layout l, Job j) {
		ItemStack cur = h.getCursorStack();
		if (cur.isEmpty()) {
			return true;
		}
		int target = -1;
		if (j.src >= 0 && (h.getSlot(j.src).getStack().isEmpty()
				|| (ItemStack.areItemsAndComponentsEqual(h.getSlot(j.src).getStack(), cur) && h.getSlot(j.src).getStack().getCount() < h.getSlot(j.src).getStack().getMaxCount()))) {
			target = j.src;
		}
		for (int s = l.invFrom; target < 0 && s <= l.invTo; s++) {
			ItemStack st = h.getSlot(s).getStack();
			if (ItemStack.areItemsAndComponentsEqual(st, cur) && st.getCount() < st.getMaxCount()) {
				target = s;
			}
		}
		for (int s = l.invFrom; target < 0 && s <= l.invTo; s++) {
			if (h.getSlot(s).getStack().isEmpty()) {
				target = s;
			}
		}
		if (target < 0) {
			return false;
		}
		click(c, h, target, 0, SlotActionType.PICKUP);
		j.src = -1;
		return true;
	}

	private static void finish(String msg, Formatting f) {
		say(msg, f);
		job = null;
	}

	private static void tickJob(MinecraftClient c) {
		Job j = job;
		if (j == null) {
			return;
		}
		if (c.player == null || !(c.currentScreen instanceof HandledScreen<?> hs) || hs.getScreenHandler().syncId != j.syncId) {
			job = null;
			return;
		}
		ScreenHandler h = hs.getScreenHandler();
		Layout l = layout(h);
		if (l == null) {
			job = null;
			return;
		}
		int budget = Math.max(1, config.clicksPerTick);
		while (budget > 0 && job == j) {
			switch (j.phase) {
				case CLEAR -> {
					// empty the grid (and the cursor) so the layout starts clean
					if (!h.getCursorStack().isEmpty()) {
						if (!stowCursor(c, h, l, j)) {
							finish("Inventory full", Formatting.RED);
							return;
						}
						budget--;
						continue;
					}
					int dirty = -1;
					for (int s : l.grid) {
						if (!h.getSlot(s).getStack().isEmpty()) {
							dirty = s;
							break;
						}
					}
					if (dirty >= 0) {
						click(c, h, dirty, 0, SlotActionType.QUICK_MOVE);
						budget--;
						if (!h.getSlot(dirty).getStack().isEmpty()) {
							finish("Inventory full, can't clear the grid", Formatting.RED);
						}
						continue;
					}
					int can = maxCrafts(h, l, j.recipe);
					j.batch = Math.min(Math.min(j.remaining, can), stackLimit(h, l, j.recipe));
					if (j.batch < 1) {
						finish(j.crafted > 0 ? "Crafted " + j.crafted + "x " + j.recipe.name
								: "Missing for " + j.recipe.name + ": " + missing(h, l, j.recipe), j.crafted > 0 ? Formatting.GREEN : Formatting.RED);
						return;
					}
					j.phase = Phase.FILL;
				}
				case FILL -> {
					// find the next cell that still needs items
					int cell = -1;
					String key = null;
					for (int i = 0; i < 9; i++) {
						String k = j.recipe.grid.get(i);
						if (k == null) {
							continue;
						}
						int slot = slotFor(l, i);
						ItemStack st = h.getSlot(slot).getStack();
						if (st.isEmpty() || (matches(st, k) && st.getCount() < j.batch)) {
							cell = slot;
							key = k;
							break;
						}
						if (!matches(st, k)) {
							finish("Something else is in the grid", Formatting.RED);
							return;
						}
					}
					ItemStack cur = h.getCursorStack();
					if (cell < 0) {
						if (!cur.isEmpty()) {
							if (!stowCursor(c, h, l, j)) {
								finish("Inventory full", Formatting.RED);
								return;
							}
							budget--;
							continue;
						}
						j.phase = Phase.WAIT;
						j.waited = 0;
						return; // give the server a moment to show the result
					}
					if (!cur.isEmpty() && !matches(cur, key)) {
						if (!stowCursor(c, h, l, j)) {
							finish("Inventory full", Formatting.RED);
							return;
						}
						budget--;
						continue;
					}
					if (cur.isEmpty()) {
						int from = -1;
						for (int s = l.invFrom; s <= l.invTo; s++) {
							if (matches(h.getSlot(s).getStack(), key)) {
								from = s;
								break;
							}
						}
						if (from < 0) {
							finish("Ran out of " + key, Formatting.RED);
							return;
						}
						click(c, h, from, 0, SlotActionType.PICKUP);
						j.src = from;
						budget--;
						continue;
					}
					int have = h.getSlot(cell).getStack().getCount();
					int need = j.batch - have;
					if (cur.getCount() <= need) {
						click(c, h, cell, 0, SlotActionType.PICKUP); // drop the whole cursor stack in
					} else {
						click(c, h, cell, 1, SlotActionType.PICKUP); // one at a time
					}
					budget--;
				}
				case WAIT -> {
					if (!h.getSlot(0).getStack().isEmpty()) {
						j.phase = Phase.TAKE;
						continue;
					}
					if (++j.waited > 40) {
						finish("No result showed up for " + j.recipe.name + ". Is the recipe saved right?", Formatting.RED);
					}
					return;
				}
				case TAKE -> {
					click(c, h, 0, 0, SlotActionType.QUICK_MOVE); // takes the result as many times as the grid allows
					j.crafted += j.batch;
					j.remaining -= j.batch;
					j.phase = Phase.SETTLE;
					j.waited = 0;
					return;
				}
				case SETTLE -> {
					if (++j.waited < 3) {
						return; // let the server catch up
					}
					boolean gridEmpty = true;
					for (int s : l.grid) {
						if (!h.getSlot(s).getStack().isEmpty()) {
							gridEmpty = false;
						}
					}
					if (!gridEmpty && !h.getSlot(0).getStack().isEmpty()) {
						// result not fully taken: probably no room left
						finish("Crafted " + j.crafted + "x " + j.recipe.name + " (inventory full?)", Formatting.YELLOW);
						return;
					}
					if (j.remaining <= 0) {
						finish("Crafted " + j.crafted + "x " + j.recipe.name, Formatting.GREEN);
						return;
					}
					j.phase = Phase.CLEAR;
				}
			}
		}
	}

	// ===================================================================== saving recipes

	static void saveGrid() {
		MinecraftClient c = MinecraftClient.getInstance();
		if (!(c.currentScreen instanceof HandledScreen<?> hs)) {
			return;
		}
		ScreenHandler h = hs.getScreenHandler();
		Layout l = layout(h);
		if (l == null) {
			return;
		}
		String[] cells = new String[9];
		boolean any = false;
		for (int r = 0; r < l.width; r++) {
			for (int col = 0; col < l.width; col++) {
				String k = keyOf(h.getSlot(l.grid[r * l.width + col]).getStack());
				cells[r * 3 + col] = k;
				any |= k != null;
			}
		}
		if (!any) {
			say("Put a recipe in the grid first", Formatting.RED);
			return;
		}
		// move it to the top-left corner (shaped recipes work anywhere in the grid)
		int minR = 3, minC = 3;
		for (int i = 0; i < 9; i++) {
			if (cells[i] != null) {
				minR = Math.min(minR, i / 3);
				minC = Math.min(minC, i % 3);
			}
		}
		Recipe rec = new Recipe();
		for (int i = 0; i < 9; i++) {
			if (cells[i] != null) {
				rec.grid.set((i / 3 - minR) * 3 + (i % 3 - minC), cells[i]);
			}
		}
		ItemStack out = h.getSlot(0).getStack();
		if (!out.isEmpty()) {
			rec.result = out.getName().getString().trim();
			rec.resultCount = out.getCount();
			rec.name = rec.result;
		} else {
			rec.name = "Recipe " + (config.recipes.size() + 1);
		}
		Recipe old = find(rec.name);
		if (old != null) {
			config.recipes.remove(old);
		}
		config.recipes.add(rec);
		config.recipes.sort(Comparator.comparing(x -> x.name.toLowerCase(Locale.ROOT)));
		save();
		say((old != null ? "Updated " : "Saved ") + rec.name + (out.isEmpty() ? " (no result showed; rename it with /namecraft rename)" : ""), Formatting.GREEN);
		Panel.refreshAll();
	}

	static Recipe find(String name) {
		for (Recipe r : config.recipes) {
			if (r.name.equalsIgnoreCase(name.trim())) {
				return r;
			}
		}
		return null;
	}

	// ===================================================================== the panel

	/** The buttons drawn on the left of a crafting screen. */
	static final class Panel {
		static Panel current;
		final HandledScreen<?> screen;
		final List<ButtonWidget> rows = new ArrayList<>();
		final Recipe[] shown;
		ButtonWidget pageLabel, prev, next;
		int page;
		int ticks;
		final int x, y, w;

		Panel(HandledScreen<?> screen, int x, int y, int w, int rowCount) {
			this.screen = screen;
			this.x = x;
			this.y = y;
			this.w = w;
			this.shown = new Recipe[rowCount];
		}

		static void refreshAll() {
			if (current != null) {
				current.refresh();
			}
		}

		List<Recipe> visible(Layout l) {
			List<Recipe> out = new ArrayList<>();
			for (Recipe r : config.recipes) {
				if (fits(r, l)) {
					out.add(r);
				}
			}
			return out;
		}

		void refresh() {
			ScreenHandler h = screen.getScreenHandler();
			Layout l = layout(h);
			if (l == null) {
				return;
			}
			List<Recipe> list = visible(l);
			int pages = Math.max(1, (list.size() + rows.size() - 1) / Math.max(1, rows.size()));
			page = Math.max(0, Math.min(page, pages - 1));
			pageLabel.setMessage(Text.literal((page + 1) + "/" + pages));
			prev.active = page > 0;
			next.active = page < pages - 1;
			for (int i = 0; i < rows.size(); i++) {
				int idx = page * rows.size() + i;
				ButtonWidget b = rows.get(i);
				if (idx >= list.size()) {
					shown[i] = null;
					b.visible = false;
					continue;
				}
				Recipe r = list.get(idx);
				shown[i] = r;
				int can = maxCrafts(h, l, r);
				b.visible = true;
				b.active = can > 0;
				b.setMessage(Text.literal(fit(r.name, w - 34) + " x" + can).formatted(can > 0 ? Formatting.WHITE : Formatting.GRAY));
				b.setTooltip(Tooltip.of(Text.literal(describe(r) + (can > 0 ? "\nClick: craft once. Shift-click: craft all " + can + "."
						: "\nMissing: " + missing(h, l, r)))));
			}
		}

		String fit(String s, int px) {
			var tr = MinecraftClient.getInstance().textRenderer;
			if (tr.getWidth(s) <= px) {
				return s;
			}
			while (s.length() > 1 && tr.getWidth(s + "..") > px) {
				s = s.substring(0, s.length() - 1);
			}
			return s + "..";
		}
	}

	static String describe(Recipe r) {
		StringBuilder sb = new StringBuilder(r.name);
		if (r.result != null && r.resultCount > 1) {
			sb.append(" (makes ").append(r.resultCount).append(")");
		}
		int[] sz = size(r);
		for (int row = 0; row < sz[0]; row++) {
			sb.append("\n");
			for (int col = 0; col < sz[1]; col++) {
				String k = r.grid.get(row * 3 + col);
				if (col > 0) {
					sb.append(" | ");
				}
				sb.append(k == null ? "-" : shortKey(k));
			}
		}
		return sb.toString();
	}

	static String shortKey(String k) {
		return k.startsWith("minecraft:") ? k.substring(10) : k;
	}

	private static void buildPanel(MinecraftClient client, Screen screen, int width, int height) {
		if (!(screen instanceof CraftingScreen) && !(screen instanceof InventoryScreen)) {
			return;
		}
		HandledScreen<?> hs = (HandledScreen<?>) screen;
		if (layout(hs.getScreenHandler()) == null) {
			return;
		}
		// to the left of the crafting window (which is 176 wide and centred)
		int room = (width - 176) / 2 - 8;
		int w = Math.max(70, Math.min(150, room));
		int x = 4, y = 6;
		List<ClickableWidget> buttons = Screens.getButtons(screen);
		int rowCount = Math.max(1, (height - y - 2 * 22 - 20) / 18);
		Panel p = new Panel(hs, x, y, w, rowCount);

		ButtonWidget save = ButtonWidget.builder(Text.literal("Save grid"), b -> saveGrid())
				.dimensions(x, y, w, 18)
				.tooltip(Tooltip.of(Text.literal("Lay out a recipe by hand, then press this. It's saved under the result's name.")))
				.build();
		buttons.add(save);
		int ry = y + 22;
		for (int i = 0; i < rowCount; i++) {
			final int idx = i;
			ButtonWidget b = ButtonWidget.builder(Text.literal(""), btn -> {
				Recipe r = p.shown[idx];
				if (r != null && job == null) {
					start(r, client.isShiftPressed() ? Integer.MAX_VALUE : 1);
				}
			}).dimensions(x, ry + i * 18, w, 16).build();
			p.rows.add(b);
			buttons.add(b);
		}
		int by = ry + rowCount * 18 + 2;
		p.prev = ButtonWidget.builder(Text.literal("<"), b -> { p.page--; p.refresh(); }).dimensions(x, by, 20, 16).build();
		p.pageLabel = ButtonWidget.builder(Text.literal("1/1"), b -> { }).dimensions(x + 22, by, w - 44, 16).build();
		p.pageLabel.active = false;
		p.next = ButtonWidget.builder(Text.literal(">"), b -> { p.page++; p.refresh(); }).dimensions(x + w - 20, by, 20, 16).build();
		buttons.add(p.prev);
		buttons.add(p.pageLabel);
		buttons.add(p.next);
		Panel.current = p;
		p.refresh();

		ScreenEvents.afterTick(screen).register(s -> {
			if (++p.ticks % 10 == 0) {
				p.refresh();
			}
		});
		ScreenEvents.afterRender(screen).register((s, ctx, mx, my, delta) -> {
			if (statusTicks > 0 && !status.isEmpty()) {
				ctx.drawTextWithShadow(client.textRenderer, status, x, by + 20, 0xFFFFFF55);
			}
		});
		ScreenEvents.remove(screen).register(s -> {
			if (Panel.current == p) {
				Panel.current = null;
			}
		});

		// a craft asked for from chat
		if (pendingRecipe != null && screen instanceof CraftingScreen) {
			Recipe r = pendingRecipe;
			int n = pendingCount;
			pendingRecipe = null;
			client.execute(() -> start(r, n));
		}
	}

	// ===================================================================== commands

	private static final SuggestionProvider<FabricClientCommandSource> NAMES = (ctx, b) -> {
		String rem = b.getRemaining().toLowerCase(Locale.ROOT);
		for (Recipe r : config.recipes) {
			if (r.name.toLowerCase(Locale.ROOT).startsWith(rem)) {
				b.suggest(r.name);
			}
		}
		return b.buildFuture();
	};

	private static int list(FabricClientCommandSource src) {
		if (config.recipes.isEmpty()) {
			src.sendFeedback(Text.literal("No recipes yet. Open a crafting table, lay one out by hand and press \"Save grid\".").formatted(Formatting.GRAY));
		}
		for (Recipe r : config.recipes) {
			src.sendFeedback(Text.literal(describe(r).replace("\n", "  /  ")).formatted(Formatting.WHITE));
		}
		src.sendFeedback(Text.literal("/namecraft make [count] <name> | delete <name> | rename \"old\" <new> | speed <clicks per tick>").formatted(Formatting.DARK_GRAY));
		return 1;
	}

	private static int make(FabricClientCommandSource src, String name, int count) {
		Recipe r = find(name);
		if (r == null) {
			src.sendError(Text.literal("No recipe called " + name));
			return 0;
		}
		pendingRecipe = r;
		pendingCount = count;
		src.sendFeedback(Text.literal("Open a crafting table and it'll craft " + (count == Integer.MAX_VALUE ? "as many " : count + "x ") + r.name).formatted(Formatting.YELLOW));
		return 1;
	}

	// ===================================================================== setup

	@Override
	public void onInitializeClient() {
		configFile = FabricLoader.getInstance().getConfigDir().resolve("namecraft.json");
		load();
		ClientTickEvents.END_CLIENT_TICK.register(c -> {
			if (statusTicks > 0) {
				statusTicks--;
			}
			tickJob(c);
		});
		ScreenEvents.AFTER_INIT.register(NameCraft::buildPanel);
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(literal("namecraft")
				.executes(ctx -> list(ctx.getSource()))
				.then(literal("list").executes(ctx -> list(ctx.getSource())))
				.then(literal("make")
						.then(argument("count", IntegerArgumentType.integer(1))
								.then(argument("name", StringArgumentType.greedyString()).suggests(NAMES)
										.executes(ctx -> make(ctx.getSource(), StringArgumentType.getString(ctx, "name"), IntegerArgumentType.getInteger(ctx, "count")))))
						.then(literal("all")
								.then(argument("name", StringArgumentType.greedyString()).suggests(NAMES)
										.executes(ctx -> make(ctx.getSource(), StringArgumentType.getString(ctx, "name"), Integer.MAX_VALUE))))
						.then(argument("name", StringArgumentType.greedyString()).suggests(NAMES)
								.executes(ctx -> make(ctx.getSource(), StringArgumentType.getString(ctx, "name"), 1))))
				.then(literal("delete")
						.then(argument("name", StringArgumentType.greedyString()).suggests(NAMES).executes(ctx -> {
							Recipe r = find(StringArgumentType.getString(ctx, "name"));
							if (r == null) {
								ctx.getSource().sendError(Text.literal("No recipe called that"));
								return 0;
							}
							config.recipes.remove(r);
							save();
							ctx.getSource().sendFeedback(Text.literal("Deleted " + r.name).formatted(Formatting.YELLOW));
							return 1;
						})))
				.then(literal("rename")
						.then(argument("old", StringArgumentType.string()).suggests((ctx, b) -> {
							for (Recipe r : config.recipes) {
								b.suggest("\"" + r.name + "\"");
							}
							return b.buildFuture();
						}).then(argument("new", StringArgumentType.greedyString()).executes(ctx -> {
							Recipe r = find(StringArgumentType.getString(ctx, "old"));
							if (r == null) {
								ctx.getSource().sendError(Text.literal("No recipe called that (put the old name in \"quotes\")"));
								return 0;
							}
							r.name = StringArgumentType.getString(ctx, "new").trim();
							config.recipes.sort(Comparator.comparing(x -> x.name.toLowerCase(Locale.ROOT)));
							save();
							ctx.getSource().sendFeedback(Text.literal("Renamed to " + r.name).formatted(Formatting.GREEN));
							return 1;
						}))))
				.then(literal("speed")
						.then(argument("clicks", IntegerArgumentType.integer(1, 40)).executes(ctx -> {
							config.clicksPerTick = IntegerArgumentType.getInteger(ctx, "clicks");
							save();
							ctx.getSource().sendFeedback(Text.literal("Name Craft: " + config.clicksPerTick + " clicks per tick").formatted(Formatting.GREEN));
							return 1;
						})))
		));
	}

	private static void load() {
		try {
			if (Files.exists(configFile)) {
				Config c = GSON.fromJson(Files.readString(configFile), Config.class);
				if (c != null) {
					config = c;
					if (config.recipes == null) {
						config.recipes = new ArrayList<>();
					}
					for (Recipe r : config.recipes) {
						if (r.grid == null) {
							r.grid = new ArrayList<>();
						}
						while (r.grid.size() < 9) {
							r.grid.add(null);
						}
						if (r.name == null) {
							r.name = r.result != null ? r.result : "Recipe";
						}
					}
				}
			}
		} catch (Exception e) {
			org.slf4j.LoggerFactory.getLogger("namecraft").warn("Couldn't read {}", configFile, e);
		}
	}

	private static void save() {
		try {
			Files.writeString(configFile, GSON.toJson(config));
		} catch (Exception e) {
			org.slf4j.LoggerFactory.getLogger("namecraft").warn("Couldn't write {}", configFile, e);
		}
	}
}
