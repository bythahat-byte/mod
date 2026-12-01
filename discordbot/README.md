# Watch bot

A Discord bot that shows who from your watch list is on the Minecraft server and pings when one of them
logs on. It merges what every linked account sees:

- **While any of your accounts is on the server** (with the Safe Logout mod in bot mode), it keeps one
  live "Online now" message up to date and pings once per join (no double pings from several accounts).
- **While none of your accounts is on**, the live message stops. `/check` (or `/online`) logs one of the
  linked accounts in through the lobby, reads the Tab list, logs out and reports.

## Commands (in Discord)

- `/online`: who on the list is online (logs in to look if no account is on)
- `/check`: look right now
- `/accounts`: which of your accounts are on the server

## Setup

1. **Install Node.js** (once): `brew install node`
2. **Make the Discord bot**: https://discord.com/developers/applications → New Application → **Bot** →
   Reset Token → copy it. On the same page, turn on **Message Content Intent**.
   Then **OAuth2 → URL Generator**: tick `bot` and `applications.commands`, and under bot permissions
   `View Channels`, `Send Messages`, `Read Message History`. Open the link and add it to your server.
3. **Get the IDs**: Discord Settings → Advanced → Developer Mode on. Right-click your server → Copy Server
   ID, right-click the channel → Copy Channel ID.
4. **Configure**: copy `config.example.json` to `config.json` and fill in the token, server ID, channel ID,
   the watch list and the Microsoft email(s) of the account(s) it may log in with.
5. **Start it**: in Terminal, `cd` into this folder, then `npm install` (once) and `npm start`.
   The first time an account logs in, the Terminal shows a Microsoft link and code: open it and sign in.
   After that it remembers the login (in the `auth` folder).
6. **In Minecraft, for each account** (with the latest Safe Logout):
   `/safelogout discord webhook <a webhook link for the same channel>` then `/safelogout discord mode bot`.

The bot only works while it's running (keep Terminal open, and the Mac awake).

## Alerts when someone comes online on Discord

Put their Discord username (or user ID) in `config.json`:

    "discordWatch": ["timo.og"],

The bot pings the role when they go from offline to online (or idle / do not disturb), and says when they
go offline (with a ping too if `pingOnLeave` is true).

- On the Bot page at https://discord.com/developers/applications, turn on **Presence Intent** and
  **Server Members Intent** (as well as Message Content Intent), then restart the bot.
- Discord only shows the bot people who are in a server the bot is in. They don't have to be in your
  server: inviting the bot to any server they're in also works, if you can.
- Someone set to "Invisible" looks offline to the bot.
