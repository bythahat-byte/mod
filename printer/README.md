# Schematic Printer

Places the blocks of the schematic you've loaded and placed in **Litematica**, around you, automatically.

1. Load and place your schematic in Litematica as usual (line it up where you want it).
2. Press **J** (change it in Controls) or type `/printer on`.
3. Walk around the build with the blocks in your inventory. Every missing block within reach gets placed
   with the right item and facing (stairs, logs, slabs, furnaces, ...).

```
/printer on | off
/printer walk on     walk to the rest of the build by itself (off = stay where you are)
/printer sprint on   sprint on long straight walks (off = always walk)
/printer speed 12       blocks per second, up to 60 (lower it if the server complains)
/printer range 4.5      how far it reaches
/printer slot 9         preferred hotbar slot for items from the inventory (an empty slot, or one holding something the build doesn't need here, is used first, so blocks used in turn all stay in the hotbar)
/printer layers 64 70   only build Y 64 to 70 (one number = one layer, "here" = your feet, "all" = everything)
/printer layers 76 100 step 2   build in batches: Y 76-77, then 78-79 once those are finished, ... up to 100, then turn off
/printer layers next | back     move the current layer range up or down by its own height
```
It never breaks blocks: anything already in the way is left alone.

With `/printer walk on` it builds lowest blocks first and, when nothing is left within reach, walks to
the next block it can place (up to 32 blocks away), hopping up single steps. It won't walk off drops
deeper than one block and skips spots it can't reach for a while. It only builds what it can reach from
the ground (about 3 blocks above your feet), so for tall walls, stand on the wall or a scaffold.

Fixing mistakes: blocks that don't match the schematic (wrong block, or facing the wrong way) are broken
with the best tool in your inventory (axe, pickaxe, shovel, ...) and the right block is placed instead.
It never breaks anything where the schematic wants air. Each spot is tried at most 3 times.
Facing/axis: every placed block is checked a moment later. If the server turned it a different way
(a log standing up instead of lying down, stairs facing round, ...) it's broken and placed again by
clicking a different face, and that face is never used for that spot again. Blocks facing the wrong
way are fixed on any layer in reach (not only the one being built), when there's a face to place
them back the right way.
Up/down facing blocks: when walking to a block, the printer picks a spot to stand where the block will
come out facing the right way: a log standing up gets the top of the block below (or the bottom of the
one above) clicked; an observer, piston, dispenser or dropper facing up or down gets placed from close
by, looking steeply down or up at it; a top slab, upside-down stairs or a top trapdoor gets the upper half
of a side face clicked. If no spot works, it goes where it can at least place it.
Temporary blocks: when a block needs a face to click that isn't there (a log standing up with nothing
above or below, a log lying sideways on top of a wall, an end rod pointing down, a block floating in the
air), the printer puts down dirt next to it where the schematic wants air, places the block against it,
then breaks the dirt with a shovel.
If that spot has nothing to hold the dirt up either, it stacks 2: e.g. for a log standing up in the air it
puts dirt 2 below (on the ground) and 1 below on top of it, or 2 above and 1 above under a ceiling. Dirt runs out → cobblestone, netherrack or cobbled deepslate.
/printer scaffold on | off       (on by default)
/printer scaffold item <id>      e.g. /printer scaffold item cobblestone
Leaning over edges: when the face that gives the right facing can only be seen from past the edge of
the block you're on (e.g. the end of the log you're standing on, for the next log of a beam along a wall
top), the printer sneaks to the edge (so you can't fall), leans over and clicks it from there, like you
would by hand. The walker also counts those edge spots when choosing where to go.
It only does this when walking is on (/printer walk on), nothing else can be placed from where you
stand, and you've stopped walking.
/printer lean on | off       (on by default)
/printer why: when it stops, this says what it thinks about the nearest blocks it still has to place
(in your inventory? something to place on? can it get the facing right from where you stand? resting?)
and the nearest wrong block. If you're out of a block it says which ones and how many.
Failed placements: after clicking a spot it waits to see if the server keeps the block before clicking it
again. If it fails 3 times from where you stand, it walks to another spot and tries from there; after 3
spots it leaves that block for a minute and carries on with the rest.
Unreachable layers: if nothing left on the lowest layer can be reached from the level you're on (e.g.
the floor below while you're standing on a wall), that layer is left for 30 s and the layers above are
built meanwhile; it's tried again after that (or when you go down to it).
Snow layers are left alone by default: a block goes straight into one layer of snow (like placing by
hand), snow is clicked on to place on top of it, and snow up to half a block deep is walked over.
Deeper snow where a block goes is skipped. To shovel snow away instead: /printer snow break
/printer snow ignore | break   (ignore by default)
/printer fix on | off        (on by default)
/printer strict on | off     on (default): only place on faces it can actually see, like a player.
                             off: also use "blind" placements, for servers without anti-cheat.
Walking only uses paths on the level you're standing on: it never jumps, never climbs onto walls,
never walks off an edge and never stands where a block still has to go. It only walks to a spot
from which the block can really be placed (a face it can see, the right way round), and it never places
a block that would wall itself in: those get placed later from outside. Blocks it can't place or
reach are left alone for 30 seconds while it does the rest.

Order: one layer at a time, bottom first. It finishes (or gives up for now on) every block of the
lowest layer near you before starting the next one up.
Walking: it only stands outside the walls of the layer it's building, at a spot from which it has
checked it can really see a face to place against. It walks inside the walls as well as
outside, and never stops to get out of an enclosure: watch you don't wall yourself in.
