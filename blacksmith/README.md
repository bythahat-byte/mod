# Blacksmith Bot

Runs the blacksmith plugin's crucible furnaces, molds and tongs on mc.mvndicraft.net.

## Teach it once

`/smith learn`, then do one round by hand. Chat shows what it picked up:

1. Open each crucible furnace and put raw iron and coal in (it learns the furnaces and the two slots).
2. Click the slot that gives you filled crucible tongs (it learns that slot, for each metal you take).
3. Right-click the molds with the crucible tongs (it learns each mold that takes metal).
   Faster: look at one mold and `/smith molds scan` to add every mold like it.
4. Pick the metal up with tongs, then put a full pair in the chest (it learns the chest).
   Or look at the chest and `/smith set chest`.

`/smith learn stop` when done. `/smith` shows what it knows.

## Run

Stand in the room with raw iron (or raw iron blocks), coal (or coal blocks), crucible tongs and tongs on you,
then `/smith start` (or bind the toggle key in Controls). It:

- crafts raw iron blocks / coal blocks into items when you run low,
- tops every furnace up with raw iron and coal,
- takes filled crucible tongs from a ready furnace and pours into empty molds one by one (3 per pair),
  then moves on to the next furnace,
- once no molds are empty, picks the cast metal up with tongs (one metal per pair: cast iron and slag share,
  steel needs its own),
- puts tongs that reach x64 in the chest and takes out an empty pair.

Settings: `/smith wait <seconds>` (furnace time, default 25), `/smith cool <seconds>` (mold cooling before
pickup, default 8), `/smith target <n>` (full tongs, default 64). Config: `config/blacksmith.json`.
