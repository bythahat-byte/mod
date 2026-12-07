# Mod Updater

Updates your mods from inside Minecraft. It compares each jar in the repository's `download/` folder
with the one in your mods folder, and downloads the newer ones. **They're used the next time you start
Minecraft** (a running game can't swap its mods).

- **Title screen:** an "Update mods" button in the top-left corner.
- **In game:** when updates are out you get a chat message with a clickable **[Update all]**.
- `/modupdate`                show which of your mods have updates (click one to update just that)
- `/modupdate all`            download every update
- `/modupdate list`           also show mods from the folder you don't have (click to install)
- `/modupdate get <mod>`      update or install one, e.g. `/modupdate get printer`
- `/modupdate branch <name>`  use another branch

Settings are in `config/modupdater.json` (repo, branch, folder, checkOnStart). It only talks to GitHub
(`api.github.com` and `raw.githubusercontent.com`), and checks each download against GitHub's file hash
before writing it. It updates itself too.
