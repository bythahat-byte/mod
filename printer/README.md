# Schematic Printer

Places the blocks of the schematic you've loaded and placed in **Litematica**, around you, automatically.

1. Load and place your schematic in Litematica as usual (line it up where you want it).
2. Press **J** (change it in Controls) or type `/printer on`.
3. Walk around the build with the blocks in your inventory. Every missing block within reach gets placed
   with the right item and facing (stairs, logs, slabs, furnaces, ...).

```
/printer on | off
/printer speed 6        blocks per second (lower it if the server complains)
/printer range 4.5      how far it reaches
/printer slot 9         hotbar slot items from the inventory are swapped into
```
It never breaks blocks: anything already in the way is left alone.
