# Name Craft

A recipe list beside the crafting table for servers whose custom items are all plain items (usually sticks)
with their own names, so the vanilla recipe book can't lay them out.

## Use

1. Open a crafting table and lay a recipe out by hand once.
2. Press **Save grid** (top left). It's saved under the result's name, with each cell remembered by the
   item's shown name (plain vanilla items by item ID).
3. From then on the recipe shows in the list on the left with how many you can make (`x12`).
   **Click** crafts once, **shift-click** crafts as many as you have materials for. Grey = missing something
   (hover to see what).

2x2 recipes also show in your normal inventory's crafting grid.

## Commands

```
/namecraft                         list saved recipes
/namecraft make [count|all] <name> craft it as soon as you next open a crafting table
/namecraft delete <name>
/namecraft rename "old name" new name
/namecraft speed <clicks per tick> default 6; lower is slower and gentler on anti-cheat
```

Recipes live in `config/namecraft.json` (editable: each cell is an item name, an item ID, or null).
