# Blacksmith Bot

Runs the blacksmith plugin's crucible furnaces, molds and tongs on mc.mvndicraft.net.

## Teach it once

`/smith learn`, then do one round by hand. Chat shows what it picked up:

1. Open each crucible furnace and put raw iron and coal in (it learns the furnaces and the two slots).
2. Click the slot that gives you filled crucible tongs (it learns that slot, for each metal you take).
3. Right-click the molds with the crucible tongs (it learns each mold that takes metal).
   Faster: look at one mold and `/smith molds scan` to add every mold like it.
   Same for furnaces: look at one crucible furnace and `/smith furnaces scan` to add every furnace like it in the row.
4. Pick the metal up with tongs, then put a full pair in the chest (it learns the chest).
   Or look at the chest and `/smith set chest`.

`/smith learn stop` when done. `/smith` shows what it knows.

## Run

Stand in the room with raw iron (or raw iron blocks), coal (or coal blocks), crucible tongs and tongs on you,
then `/smith start` (or bind the toggle key in Controls). It:

- crafts raw iron blocks / coal blocks into items when you run low,
- visits every ready furnace in a row along the wall (a furnace round), until it has enough metal for all the
  empty molds, then pours it all, then takes the empty crucible tongs back down the row. Add the whole row with
  `/smith furnaces scan` while looking at one furnace,
- at each furnace, in this order:
  1. takes out any crucible tongs that have filled up ("Tongs (Steel x3)" etc.), so no metal goes to waste,
  2. puts empty "Tongs (Crucible)" into the free dark slots under the three bars,
  3. raw iron and coal (coal goes in the slot right below the raw iron): a full stack of each in every furnace at
     the start, then none at all until every furnace has used its stack up (no raw iron or coal left and too
     the bottom of every bar under 1, ignoring the residue), then a full stack in each again,
  4. clicks "Fill Crucible Tongs" (the X box at the bottom right), takes out any that filled straight away,
     then closes it and comes back after the furnace time,
- pours the filled crucible tongs into empty ingot casts one by one (3 per pair), remembering which metal went
  into each cast,
- takes the empty crucible tongs back to the furnace they came from,
- remembers which molds are filled and with what (saved, so it survives restarts; `/smith molds reset` marks
  them all empty if you cleared them by hand),
- once every mold is filled, goes round and picks them all up in one round, then starts filling again. It
  picks up with normal tongs of the same metal, or empty tongs (casts with cast iron or slag need cast iron
  tongs, casts with steel need steel tongs). A cast it isn't sure about gets empty tongs first, else each
  metal's tongs once,
- puts tongs that reach x64 in the chest and takes out an empty pair.

Settings: `/smith delay <ticks>` (time between clicks in the furnace menu, default 20 = 1 second; raise it if the server drops clicks), `/smith wait <seconds>` (furnace time, default 25), `/smith cool <seconds>` (mold cooling before
pickup, default 8), `/smith target <n>` (full tongs, default 64). `/smith debug` turns on grey chat lines for every decision (what it's going to do next and why), what's in each furnace when it opens, each click it makes there, and each pour and pickup. Config: `config/blacksmith.json`.

## Crafting bot (/smithtable or /craftbot)

For the smithing table, the crafting table, or any block with a menu. Every recipe is different, so it learns
from you, and it can keep several recipes by name:

1. `/smithtable learn <name>` (e.g. `/smithtable learn kyiv`), right-click the table, make one item by hand: put
   the items in, click the result, pick from any menu that pops up after it (like the "Crafting" menu where you
   choose the helm), take the item out if it doesn't go to your inventory by itself. Then `/smithtable learn stop`.
   It lists the clicks it learned and which menu each was in.
2. Stand next to the table and `/smithtable start <name>` (or `/smithtable start <name> <count>`; without a name it
   uses the last one). It repeats the same clicks: items are found in your inventory by what they are, results and
   choices are found by their name, and clicks in a pop-up menu wait for that menu to open. Items still sitting in
   the grid from the last craft (a stack of 64 in each slot) aren't put in again. It stops when you run out of an
   item, or after `<count>`.

Settings: `/smithtable delay <ticks>` (time between clicks, default 20 = 1 second), `/smithtable debug`,
`/smithtable status` (all learned recipes and their clicks), `/smithtable forget <name>`.

## Anvil (forging armor plates)

Forges the hot metal in your tongs into items at the anvil:

1. Right-clicks the anvil with tongs that hold metal, for example "Tongs (Cast Iron x64)". Any metal works, including steel.
2. In the anvil menu, clicks the **Armor** tab, then **Armor Plate**.
3. In the Item Hopper screen, clicks **Master**.
4. Left-clicks the top of the anvil with the hammer, then hits each white bullseye as it pops up.
5. Right-clicks the anvil with empty tongs, then right-clicks the cauldron to quench the plate.
6. Puts the finished plates in the chest.

It repeats until no tongs have 4 or more metal left.

### Teach it once

Run `/anvil learn` and do one round by hand. It learns the anvil (the block you right-click with metal in your tongs), the cauldron, the chest, and **what the bullseye is**. The bullseye is whatever is under your crosshair each time you hit one. Run `/anvil learn stop` when you're done.

You can also set things yourself. Look at each block and run `/anvil set anvil`, `/anvil set cauldron` or `/anvil set chest`.

The bot walks in straight lines only. It walks forward until it's right up against the anvil, looking down on it, and does the smithing. To store, it backs away (still facing the anvil) until it's level with the chest, turns to the chest, steps forward if it's out of reach, and deposits. Then it backs up onto the line to the anvil, turns, and walks forward again. Start it standing in line with the anvil, the way you'd walk up to it.

### Run

Have tongs with metal, empty tongs and a hammer on you. Then run `/anvil start` (until the metal runs out) or `/anvil start <count>` to make that many and stop. `/anvil stop` stops it, and `/anvil` shows what it knows.

### Settings

| Command | Default | What it does |
|---|---|---|
| `/anvil set tab <name>` | armor | the tab to open in the anvil menu |
| `/anvil set item <name>` | armor plate | the item to make |
| `/anvil set hammer <name>` | master | the choice in the Item Hopper screen |
| `/anvil set metal <n>` | 4 | metal used per item |
| `/anvil set store <n>` | 1 | store the items once you have this many |
| `/anvil set delay <ticks>` | 20 | wait before each menu click (20 ticks = 1 second); raise it if the server lags |
| `/anvil set hits <n>` | 0 | stop after this many hits (0 = hit every bullseye until none are left) |
| `/anvil debug` | off | toggles chat messages for every bullseye seen and every hit (for bug reports) |
| `/anvil set bullseye auto` | | forget the learned bullseye |

Settings are saved in `config/anvil.json`.
