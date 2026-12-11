# Cheese Bot

Runs the cheese-press room by itself. Minecraft 1.21.11, Fabric.

One run does this:

1. Takes **cow curds** from the cow-curd chests and puts them in the **cow presses**, then does the same for **sheep**.
2. Walks to every press and right-clicks it over and over for a moment with a **clock** in hand. This starts the pressing.
3. When **300 s** have passed since the **first** clock click, does the cow presses again with a **stick**. This unlocks them.
4. Picks up the cheese lying on the ground and puts it in the **cheese cellar** chests.
5. When **400 s** have passed since the first clock click, does the stick round for the **sheep** presses, then picks up and stores that cheese too.

You don't need the `;` autoclicker for this. The bot right-clicks every tick by itself.

## Setting it up

**Usually there's nothing to set up.** The first `/cheese start` finds everything by itself, from the layout in the screenshots and videos:

- **Cow presses:** the press block at x 113932–113948, clicked from the four aisles (z ≈ 26050, 26052.7, 26054.7, 26056.7) facing south.
- **Sheep presses:** the press block at x 113922–113928, clicked from the same aisles.
- **Cow curd chests:** every chest (any way round) with a side you can click, south of z 26058, at x 113930–113949.
- **Sheep curd chests:** the same, at x 113916–113929.
- Chests with a "reserved" or "trade" sign on them are left alone.
- **Cheese cellar:** every chest with a "Cheese Cellar" sign near 113947 55 26057. The left (north) ones are filled first.

Be in the press room when you run it. To look again, run `/cheese scan`. It says how many of each it found; send me that line if a number looks wrong.

To add things by hand instead (the found ones are kept), look at each thing and run the command for it:

| What | Command |
|---|---|
| a chest with cow curds | `/cheese add cowchest` |
| a chest with sheep curds | `/cheese add sheepchest` |
| a cow press (the left row) | `/cheese add cowpress` |
| a sheep press (the right row) | `/cheese add sheeppress` |
| a cheese cellar chest | `/cheese add cellar` |

Look at the part of the press that you normally right-click. The bot aims at that same spot.

Cellar chests are filled in the order you added them.

**A whole row at once:**

1. Look at one corner block and run `/cheese pos1`.
2. Look at the opposite corner and run `/cheese pos2`.
3. Look at one press and run `/cheese fill cowpress`.

This adds every block of that same type inside the box. It works the same for `sheeppress`, `cowchest`, `sheepchest` and `cellar`.

| Command | What it does |
|---|---|
| `/cheese list` | shows everything that's been added |
| `/cheese remove` | removes the thing you're looking at |
| `/cheese clear <kind>` or `/cheese clear all` | removes a whole list, or everything |

Everything is saved in `config/cheesebot.json`.

## Running it

Have a **clock** and a **stick** somewhere in your inventory. Leave some free slots for curds and cheese.

| Command | What it does |
|---|---|
| `/cheese start` | runs everything |
| `/cheese start clock` | starts from the clock round (presses already filled) |
| `/cheese start stick` | stick rounds now (cow, then sheep), no waiting |
| `/cheese start collect` | starts from picking up the cheese |
| `/cheese start deposit` | only stores the cheese |
| `/cheese timer` | only the timer part: clock round, then the stick rounds (cow at 300 s, sheep at 400 s); no filling, picking up or storing |
| `/cheese only fill` | only fills the presses with curds, then stops |
| `/cheese only clock` | only the clock round |
| `/cheese only stick` | only the stick rounds, right now (no waiting) |
| `/cheese only collect` | only picks up the cheese |
| `/cheese only deposit` | only stores the cheese in the cellar |
| `/cheese stop` | stops |
| `/cheese status` | shows the current phase and how much of the wait is left |

## Settings

| Command | Default | What it does |
|---|---|---|
| `/cheese wait cow <seconds>` | 300 | time from the first clock click until the cow stick round |
| `/cheese wait sheep <seconds>` | 400 | time from the first clock click until the sheep stick round |
| `/cheese click <seconds>` | 1 | how long each press is right-clicked |
| `/cheese loop on\|off` | off | start over after the cheese is stored |
| `/cheese reach <blocks>` | 4 | how far away it stands to click |
| `/cheese word cow\|sheep\|curd\|cheese <text>` | | which item names count; for example, curds need "cow" and "curd" in the name |

## Notes

- It fills one press until it's full before moving to the next.
- A press counts as full when it won't take all the curds you're carrying.
- A curd chest counts as empty when it has no curds of that kind left.
- When the bot can't reach something, it says "Skipped x y z" and carries on.
- Cheese is picked up within 6 blocks of the presses.
- When your inventory fills up while picking up cheese, the bot stores the cheese first, then comes back for the rest.
