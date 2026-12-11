# Ballista Trajectory

Shows where your ballista bolt will land on mc.mvndicraft.net: a thin solid line along the flight path (only you can see it),
a green ring where it hits, and the distance, landing spot and flight time on the action bar.

The ballista is a server plugin, so the bolt's speed, drop and drag aren't published anywhere. Instead the mod
**learns them from your own shots**: right-click a ballista to load it, left-click to fire one bolt, and it fits the numbers from how that
bolt actually flew. Every later shot refines them. Until then the arc is orange and only a guess.

It shows once you right-click a ballista (while you stay within 10 blocks of it), while riding something, or while holding an item with "bolt" in its name. After two shots it works out whether bolts follow where you look or the way the ballista itself faces, and uses whichever matches.

```
/ballista                     status and what it has learned
/ballista on | off            turn it on/off (or bind "Toggle trajectory" in Controls)
/ballista always on | off     show it all the time, not just at a ballista
/ballista target here         target = the block you're looking at (up to 600 blocks)
/ballista target <x> <y> <z>  target = those coordinates
/ballista target clear
/ballista reset               forget what it learned
```
With a target set, the action bar also shows the yaw and pitch to aim at to hit it, and how far up/down and
left/right you are from that.

Every left click counts as a possible shot, whether you click the ballista entity, a block or the air. For 3 seconds afterwards, the
first thing that flies off from near you is tracked as the bolt. That covers bolts the plugin spawns new, and bolts that sit there
and then get launched. So you don't need to right-click the ballista first; just left-click it to fire.

Otherwise, only shots that leave from right next to you, roughly where you're looking, are learned from, so other
people's bolts don't mess it up. Check the server's rules before using it.
