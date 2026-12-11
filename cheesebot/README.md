# Cheese Bot

Runs the cheese-press room by itself. Minecraft 1.21.11, Fabric.

One run does this:

1. Takes **cow curds** from the cow-curd chests and puts them in the **cow presses**, then does the same for **sheep**.
2. Walks to every press and right-clicks it over and over for a moment with a **clock** in hand. This starts the pressing.
3. Waits until **300 s** have passed since the **first** clock click.
4. Does the same round again with a **stick**. This unlocks the presses.
5. Picks up the cheese lying on the ground around the presses.
6. Puts the cheese in the **cheese cellar** chests.

You don't need the `;` autoclicker for this. The bot right-clicks every tick by itself.

## Setting it up (once)

Look at each thing and run the command for it:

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
| `/cheese start stick` | starts from the stick round |
| `/cheese start collect` | starts from picking up the cheese |
| `/cheese start deposit` | only stores the cheese |
| `/cheese stop` | stops |
| `/cheese status` | shows the current phase and how much of the wait is left |

## Settings

| Command | Default | What it does |
|---|---|---|
| `/cheese wait <seconds>` | 300 | time from the first clock click until the stick round |
| `/cheese click <seconds>` | 1.5 | how long each press is right-clicked |
| `/cheese loop on\|off` | off | start over after the cheese is stored |
| `/cheese reach <blocks>` | 4 | how far away it stands to click |
| `/cheese word cow\|sheep\|curd\|cheese <text>` | | which item names count; for example, curds need "cow" and "curd" in the name |

## Notes

- A press counts as full when it won't take all the curds you're carrying.
- A curd chest counts as empty when it has no curds of that kind left.
- When the bot can't reach something, it says "Skipped x y z" and carries on.
- Cheese is picked up within 6 blocks of the presses.
- When your inventory fills up while picking up cheese, the bot stores the cheese first, then comes back for the rest.
