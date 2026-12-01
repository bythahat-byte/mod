// Discord bot: merges "who is online" from every linked Minecraft account.
//
// Each account's game (with the Safe Logout mod, "/safelogout discord mode bot") keeps a heartbeat
// message in the Discord channel. This bot reads them, keeps ONE live list while any account is on,
// pings once when someone on the watch list joins, and when no account is on, /check logs one of the
// linked accounts in (through the lobby) to look, then logs it out again.

const fs = require('fs');
const path = require('path');
const { Client, GatewayIntentBits, SlashCommandBuilder, Events } = require('discord.js');

const CONFIG = JSON.parse(fs.readFileSync(path.join(__dirname, 'config.json'), 'utf8'));
const STATE_FILE = path.join(__dirname, 'state.json');
const state = fs.existsSync(STATE_FILE) ? JSON.parse(fs.readFileSync(STATE_FILE, 'utf8')) : {};
const saveState = () => fs.writeFileSync(STATE_FILE, JSON.stringify(state, null, 2));

const watch = new Map((CONFIG.watch || []).map(n => [n.toLowerCase(), n]));
const freshMs = (CONFIG.heartbeatFreshSeconds || 90) * 1000;
const isWatched = name => watch.size === 0 || watch.has(name.toLowerCase());

// Discord users to watch (username like "timo.og", or user ID): ping when they come online on Discord
const discordWatch = (CONFIG.discordWatch || []).map(x => String(x).toLowerCase().replace(/^@/, ''));
const intents = [GatewayIntentBits.Guilds, GatewayIntentBits.GuildMessages, GatewayIntentBits.MessageContent];
if (discordWatch.length) intents.push(GatewayIntentBits.GuildPresences, GatewayIntentBits.GuildMembers);
const client = new Client({ intents });
let channel;

// ---------------------------------------------------------------- heartbeats from the linked accounts

/** account (lower case) -> { account, online, time, listed: [...] } from the newest heartbeat */
const heartbeats = new Map();

async function readHeartbeats() {
  const messages = await channel.messages.fetch({ limit: 50 });
  for (const m of messages.values()) {
    if (!m.webhookId || !m.content.startsWith('`SLHB` ')) continue;
    try {
      const hb = JSON.parse(m.content.slice(7));
      const key = String(hb.account).toLowerCase();
      const old = heartbeats.get(key);
      if (!old || hb.time > old.time) {
        if (!old || old.online !== hb.online) console.log('Heartbeat: ' + hb.account + (hb.online ? ' is on ' + hb.server : ' went offline'));
        heartbeats.set(key, hb);
      }
    } catch { /* not ours */ }
  }
}

/** Accounts that are on the server right now (fresh heartbeat saying online). */
function onlineAccounts() {
  const now = Date.now();
  return [...heartbeats.values()].filter(hb => hb.online && now - hb.time < freshMs);
}

/** Watched players seen by any online account, spelled as the server shows them. */
function mergedOnline(accounts) {
  const seen = new Map();
  for (const hb of accounts) for (const n of hb.listed || []) if (isWatched(n)) seen.set(n.toLowerCase(), n);
  return seen;
}

// ---------------------------------------------------------------- live message + pings

let known = null; // watched players online at the last update (null = nobody watching)

async function setLive(text) {
  if (state.liveText === text) return;
  state.liveText = text;
  try {
    if (state.liveMessageId) {
      const msg = await channel.messages.fetch(state.liveMessageId);
      await msg.edit({ content: text, allowedMentions: { parse: [] } });
    } else throw new Error('none');
  } catch {
    const msg = await channel.send({ content: text, allowedMentions: { parse: [] } });
    state.liveMessageId = msg.id;
  }
  saveState();
}

async function update() {
  try {
    await readHeartbeats();
  } catch (e) {
    console.error('Could not read the channel:', e.message);
    return;
  }
  const accounts = onlineAccounts();
  if (accounts.length === 0) {
    if (known !== null) {
      known = null;
      await setLive(':black_circle: **No linked account is online.** Last checked <t:' + Math.floor(Date.now() / 1000) + ':R>. Use `/check` to log in and look.');
    }
    return;
  }
  const now = mergedOnline(accounts);
  if (known === null) {
    if (now.size > 0) await channel.send({ content: 'Already online: **' + [...now.values()].join(', ') + '**', allowedMentions: { parse: [] } });
  } else {
    for (const [key, name] of now) {
      if (!known.has(key)) {
        await channel.send({ content: (CONFIG.ping ? CONFIG.ping + ' ' : '') + ':red_circle: **' + name + '** just came online', allowedMentions: { parse: ['users', 'roles', 'everyone'] } });
      }
    }
    for (const [key, name] of known) {
      if (!now.has(key)) {
        const ping = CONFIG.pingOnLeave === false ? '' : (CONFIG.ping ? CONFIG.ping + ' ' : '');
        await channel.send({ content: ping + ':white_circle: **' + name + '** went offline', allowedMentions: { parse: ping ? ['users', 'roles', 'everyone'] : [] } });
      }
    }
  }
  known = now;
  const list = now.size ? ':red_circle: **Online now:** ' + [...now.values()].join(', ') : ':green_circle: **Nobody on the list is online**';
  await setLive(list + '\n-# watching from ' + accounts.map(a => a.account).join(', ') + ', updated <t:' + Math.floor(Date.now() / 1000) + ':R>');
}

// ---------------------------------------------------------------- logging an account in to look

let checking = false;

function checkWithAccount(account) {
  const mineflayer = require('mineflayer');
  return new Promise((resolve, reject) => {
    const bot = mineflayer.createBot({
      host: CONFIG.server,
      username: account,
      auth: 'microsoft',
      version: CONFIG.minecraftVersion || false,
      profilesFolder: path.join(__dirname, 'auth'),
      onMsaCode: data => console.log('\n>>> First login for ' + account + ': open ' + data.verification_uri + ' and enter code ' + data.user_code + '\n'),
    });
    let spawns = 0;
    let done = false;
    const finish = (err, names) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      try { bot.quit(); } catch { /* already gone */ }
      err ? reject(err) : resolve(names);
    };
    const timer = setTimeout(() => finish(new Error('timed out getting into the server')), 120000);
    bot.on('resourcePack', () => bot.acceptResourcePack());
    bot.on('kicked', reason => finish(new Error('kicked: ' + JSON.stringify(reason))));
    bot.on('error', err => finish(err));
    bot.on('end', () => finish(new Error('disconnected')));
    bot.on('windowOpen', window => {
      setTimeout(() => bot.clickWindow((CONFIG.lobbyMenuSlot ?? 11), 0, 0).catch(() => {}), 800);
    });
    bot.on('spawn', () => {
      spawns++;
      if (spawns === 1) {
        // the lobby: pick the server selector and open it
        setTimeout(() => {
          bot.setQuickBarSlot(Math.max(0, (CONFIG.lobbyHotbarSlot || 5) - 1));
          setTimeout(() => bot.activateItem(), 500);
        }, 5000);
      } else if (spawns === 2) {
        // the actual server: give the Tab list time to fill in, then read it
        setTimeout(() => finish(null, Object.values(bot.players).map(p => p.username)), 8000);
      }
    });
  });
}

async function check() {
  if (onlineAccounts().length > 0) return { source: 'live', names: [...mergedOnline(onlineAccounts()).values()] };
  if (checking) throw new Error('already checking, try again in a minute');
  const accounts = CONFIG.accounts || [];
  if (accounts.length === 0) throw new Error('no linked accounts in config.json');
  checking = true;
  try {
    let lastErr;
    for (const account of accounts) {
      try {
        console.log('Logging in as ' + account + ' to check...');
        const all = await checkWithAccount(account);
        const names = all.filter(isWatched);
        await setLive((names.length ? ':red_circle: **Online at last check:** ' + names.join(', ') : ':green_circle: **Nobody on the list was online**')
          + '\n-# checked by logging in, <t:' + Math.floor(Date.now() / 1000) + ':R>. No linked account is on, so this is not live.');
        return { source: 'check', names, account };
      } catch (e) {
        lastErr = e;
        console.error('Check with ' + account + ' failed:', e.message);
      }
    }
    throw lastErr;
  } finally {
    checking = false;
  }
}

// ---------------------------------------------------------------- Discord commands

const commands = [
  new SlashCommandBuilder().setName('online').setDescription('Who on the watch list is online right now'),
  new SlashCommandBuilder().setName('check').setDescription('Look now (logs a linked account in if none is on)'),
  new SlashCommandBuilder().setName('accounts').setDescription('Which linked accounts are on the server'),
].map(c => c.toJSON());

// ---------------------------------------------------------------- Discord presence of watched users

const isUp = st => !!st && st !== 'offline' && st !== 'invisible';
/** user id -> true/false (online on Discord) */
const discordOn = new Map();
const watchedUser = user => user && (discordWatch.includes(user.id) || discordWatch.includes(user.username.toLowerCase())
  || (user.globalName && discordWatch.includes(user.globalName.toLowerCase())));
const label = user => '**' + (user.globalName || user.username) + '**' + (user.globalName && user.globalName !== user.username ? ' (' + user.username + ')' : '');

client.on(Events.PresenceUpdate, async (oldPresence, newPresence) => {
  const user = newPresence.user || newPresence.member?.user;
  if (!watchedUser(user) || !channel) return;
  const now = isUp(newPresence.status);
  const was = discordOn.has(user.id) ? discordOn.get(user.id) : isUp(oldPresence?.status);
  if (was === now) return; // e.g. online -> idle, or the same change seen in a second server
  discordOn.set(user.id, now);
  if (now) {
    await channel.send({ content: (CONFIG.ping ? CONFIG.ping + ' ' : '') + ':green_circle: ' + label(user) + ' is now online on Discord'
      + (newPresence.status !== 'online' ? ' (' + newPresence.status + ')' : ''), allowedMentions: { parse: ['users', 'roles', 'everyone'] } });
  } else {
    const ping = CONFIG.pingOnLeave && CONFIG.ping ? CONFIG.ping + ' ' : '';
    await channel.send({ content: ping + ':white_circle: ' + label(user) + ' went offline on Discord', allowedMentions: { parse: ping ? ['users', 'roles', 'everyone'] : [] } });
  }
});

async function startDiscordWatch() {
  if (!discordWatch.length) return;
  const found = new Set();
  const online = [];
  for (const guild of client.guilds.cache.values()) {
    let members;
    try {
      members = await guild.members.fetch({ withPresences: true });
    } catch (e) {
      console.error('Could not read the members of ' + guild.name + ': ' + e.message);
      continue;
    }
    for (const m of members.values()) {
      if (!watchedUser(m.user) || found.has(m.id)) continue;
      found.add(m.id);
      const up = isUp(m.presence?.status);
      discordOn.set(m.id, up);
      if (up) online.push(label(m.user));
    }
  }
  console.log('Watching on Discord: ' + (found.size ? found.size + ' user(s) found' : 'nobody found yet'));
  if (found.size < discordWatch.length) {
    console.log('Not found in any server the bot is in: some of ' + discordWatch.join(', ')
      + '. The bot can only see people who share a server with it.');
  }
  if (online.length) await channel.send({ content: 'Online on Discord right now: ' + online.join(', '), allowedMentions: { parse: [] } });
}

client.once(Events.ClientReady, async () => {
  console.log('Logged in to Discord as ' + client.user.tag);
  channel = await client.channels.fetch(CONFIG.channelId);
  if (CONFIG.guildId) await client.guilds.cache.get(CONFIG.guildId)?.commands.set(commands);
  else await client.application.commands.set(commands);
  await startDiscordWatch();
  await update();
  setInterval(update, 15000);
});

client.on(Events.InteractionCreate, async interaction => {
  if (!interaction.isChatInputCommand()) return;
  if (interaction.commandName === 'accounts') {
    const on = onlineAccounts().map(a => a.account);
    const linked = [...heartbeats.values()].map(a => a.account);
    const ages = [...heartbeats.values()].map(a => a.account + ' (' + Math.round((Date.now() - a.time) / 1000) + 's ago, ' + (a.online ? 'online' : 'offline') + ')');
    return interaction.reply({ content: 'On the server: **' + (on.join(', ') || 'none') + '**\nLast heartbeats: ' + (ages.join(', ') || 'none') + '\nCan log in to check: ' + ((CONFIG.accounts || []).length) + ' account(s)', ephemeral: true });
  }
  if (interaction.commandName === 'online' && onlineAccounts().length > 0) {
    const names = [...mergedOnline(onlineAccounts()).values()];
    return interaction.reply({ content: names.length ? 'Online now: **' + names.join(', ') + '**' : 'Nobody on the list is online.', ephemeral: true });
  }
  // /check, or /online with nobody on: log in to look
  await interaction.deferReply({ ephemeral: true });
  try {
    const r = await check();
    const list = r.names.length ? '**' + r.names.join(', ') + '**' : 'nobody on the list';
    await interaction.editReply(r.source === 'live' ? 'Online now: ' + list : 'Logged in to look: ' + list + ' online.');
  } catch (e) {
    await interaction.editReply('Could not check: ' + e.message);
  }
});

client.login(CONFIG.discordToken).catch(e => {
  if (/disallowed intents/i.test(e.message)) {
    console.error('Discord refused the login: turn on "Presence Intent" and "Server Members Intent" (and "Message Content Intent")'
      + ' on the Bot page at https://discord.com/developers/applications, then start the bot again.');
  } else console.error('Could not log in to Discord: ' + e.message);
  process.exit(1);
});
