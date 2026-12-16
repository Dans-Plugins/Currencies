'use strict'
// Adversarial live scenarios for Currencies (run.sh --suite adversarial). Where smoke.js checks
// that every command works, this hunts for the ways a real server loses or duplicates coins:
//
//   adv-setup             factions Alpha (Alice owner, Mia member) and Beta (Sam owner); currencies
//                         Doubloon (gold nugget) and Forge (oak planks) for Alpha, Penny (iron nugget)
//                         for Beta; a starting stock of minted coins; the conservation baseline
//   adv-concurrency       same-name creates at the same moment (exact and differing in case), renames
//                         onto one name at once, rename against create, mint spam from two players,
//                         coinpurse + mint + rename sent together, coinpurse reopen spam
//   adv-items             counterfeits (named nugget via /give and via a real anvil), crafting table,
//                         crafter block, hopper into a furnace, placing a coin block, number-key and
//                         offhand swaps into the coinpurse, dropping coins out of it
//   adv-members           a member holding a balance is kicked, rejoins and leaves; a sole member
//                         leaves a faction that owns a currency (which disbands it)
//   adv-disconnect        disconnecting with the coinpurse open (and coins on the cursor); quitting
//                         straight after /currency mint; moving coins in and out of the coinpurse and
//                         quitting + rejoining inside the 1 s delayed sync save (no loss, no duplication)
//   adv-stop-open         /stop while two coinpurses are open            (then a restart)
//   adv-kill-deposit      coins put into the coinpurse, then SIGKILL       (then a restart)
//   adv-kill-withdraw     coins taken out of the coinpurse, then SIGKILL   (then a restart)
//   adv-kill-open         coins taken out of a coinpurse kept open, save-all, then SIGKILL (then a restart)
//   adv-kill-storm        mints and coinpurse cycles from two players, SIGKILL mid-flight
//   adv-verify            after each restart: startup is clean (no H2 corruption) and coins are conserved
//   adv-disband           disbanding a faction whose currency has outstanding balances (by its owner
//                         and by an operator)
//   adv-creative          a creative-mode player copying a coin item
//
// Conservation invariant: for every currency, coins in players' inventories + coins lying on the
// ground + every player's coinpurse balance = the currency's minted total. Nothing in the plugin is
// documented to destroy coins (retiring a currency only stops minting), so the expected difference
// is zero. Each invariant check compares the difference with the one recorded by the previous check
// (kept in adv-state.json across boots), so a scenario that breaks conservation fails on its own
// and the scenarios after it are still judged on their own effect.

const fs = require('fs')
const path = require('path')
const { Rcon, makeBot, ServerLog, exceptionsIn, stallsIn, sleep, VERSION } = require('./lib')

const PHASE = process.argv[2]
const RESULTS = process.env.SMOKE_RESULTS
const SERVER = process.env.SMOKE_SERVER
const SMOKE_DIR = path.dirname(RESULTS)
const STATE_FILE = path.join(SMOKE_DIR, 'adv-state.json')
const BOOT = Number(process.env.SMOKE_BOOT || 0)
const NAMES = { alice: 'Alice', mia: 'Mia', sam: 'Sam', ben: 'Ben' }
const INTERNAL_ERROR = /An internal error occurred|An unexpected error occurred|Something went wrong/i
const UUID = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/gi

// Item components (custom_name, custom_data) replaced NBT tags in 1.20.5; the crafter arrived in 1.21.
const [MAJOR, MINOR, PATCH] = VERSION.split('.').map(Number)
const verAtLeast = (a, b, c) => MAJOR > a || (MAJOR === a && (MINOR > b || (MINOR === b && (PATCH || 0) >= c)))
const COMPONENTS = verAtLeast(1, 20, 5)
const HAS_CRAFTER = verAtLeast(1, 21, 0)

let rcon
let serverLog
let state
const bots = {}

// ---- state, results ----------------------------------------------------------------------------

function loadState () {
  try { return JSON.parse(fs.readFileSync(STATE_FILE, 'utf8')) } catch (e) { return { ids: {}, lastDelta: null, notes: {} } }
}
function saveState () { fs.writeFileSync(STATE_FILE, JSON.stringify(state, null, 2)) }

function record (r) {
  fs.appendFileSync(RESULTS, JSON.stringify({ phase: PHASE, boot: BOOT, suite: 'adversarial', ...r }) + '\n')
  const mark = r.pass ? 'PASS' : (r.known ? 'KNOWN' : 'FAIL')
  console.log(`  ${mark} ${r.id}  ${r.actor || ''} ${r.command || ''}${r.pass ? '' : `\n       ${r.detail || ''}`}${r.exceptions && r.exceptions.length ? `\n       ${r.exceptions.length} exception(s) logged` : ''}`)
}

// Runs one check: `fn` returns { pass, detail, reply, known }. Exceptions logged while it ran fail
// the check unless meta.exceptionsInformational (races whose losing side is expected to log).
async function check (id, meta, fn) {
  serverLog.mark()
  let r
  try {
    r = await fn()
  } catch (e) {
    r = { pass: false, detail: `harness error: ${e.message}`, harnessError: true }
  }
  await sleep(600)
  const text = serverLog.take()
  const exceptions = exceptionsIn(text)
  const stalls = stallsIn(text)
  const counted = meta.exceptionsInformational ? [] : exceptions
  const pass = !!r.pass && counted.length === 0
  let detail = r.pass && counted.length ? `expected behaviour seen, but the server logged ${counted.length} exception(s)` : r.detail
  if (meta.exceptionsInformational && exceptions.length) detail = `${detail || ''} (${exceptions.length} exception(s) logged, informational)`.trim()
  const known = pass ? undefined : (r.known || meta.known || (r.harnessError && meta.harnessErrorKnown) || undefined)
  record({ id, ...meta, known, pass, detail, reply: r.reply, data: r.data, exceptions, stalls: stalls || undefined })
  return { pass, ...r }
}

const note = (id, detail, data) => record({ id, pass: true, actor: 'harness', command: '(note)', detail, data })

// ---- bots, chat, RCON --------------------------------------------------------------------------

async function connect (key) {
  const bot = await makeBot(NAMES[key])
  bot.raw = []
  // Raw chat packets, which keep the click events (the info buttons carry the currency id) that
  // the parsed chat text drops.
  const keepRaw = (packet) => { try { bot.raw.push(JSON.stringify(packet)) } catch (e) {} }
  bot._client.on('system_chat', keepRaw)
  bot._client.on('chat', keepRaw)
  bot.gone = false
  bot.on('end', () => { bot.gone = true })
  bot.on('error', (e) => { console.log(`    note: ${NAMES[key]} connection error: ${e.message}`); bot.gone = true })
  bots[key] = bot
  return bot
}

// Sends a command and waits for a reply line matching `expect`.
async function say (who, command, expect, ms = 10000) {
  const bot = bots[who]
  const wait = (bot.lastChatAt || 0) + 900 - Date.now()
  if (wait > 0) await sleep(wait)
  bot.lastChatAt = Date.now()
  const start = bot.log.length
  const rawStart = bot.raw.length
  bot.chat(command)
  const deadline = Date.now() + ms
  while (Date.now() < deadline) {
    const lines = bot.log.slice(start)
    if (lines.some(l => expect.test(l))) { await sleep(250); return { matched: true, lines: bot.log.slice(start), raw: bot.raw.slice(rawStart) } }
    if (lines.some(l => INTERNAL_ERROR.test(l))) return { matched: false, lines, raw: bot.raw.slice(rawStart) }
    await sleep(100)
  }
  return { matched: false, lines: bot.log.slice(start), raw: bot.raw.slice(rawStart) }
}

// `/currency list` shows 10 currencies a page; this reads pages until `expect` matches or the pages run out.
const LIST_MAX_PAGES = 10
async function sayAllPages (who, command, expect, ms = 6000) {
  let all = []
  for (let page = 1; page <= LIST_MAX_PAGES; page++) {
    const { matched, lines } = await say(who, `${command} ${page}`, new RegExp(`${expect.source}|Invalid page|Next page|no currencies`, 'i'), ms)
    all = all.concat(lines)
    if (lines.some(l => expect.test(l))) return { matched: true, lines: all }
    if (!matched || lines.some(l => /Invalid page|no currencies/i.test(l))) break
  }
  return { matched: false, lines: all }
}

// Sends a command without waiting, bypassing the spacing `say` keeps, for races and spam.
function fire (who, command) { bots[who].chat(command) }

async function cmd (id, who, command, expect, opts = {}) {
  return check(id, { actor: NAMES[who], command, expect: String(expect), known: opts.known }, async () => {
    const { matched, lines } = await say(who, command, expect, opts.ms)
    return { pass: matched, reply: lines, detail: matched ? undefined : `expected ${expect}, got ${JSON.stringify(lines.slice(-6))}` }
  })
}

const rc = async (c) => rcon.cmd(c)

// Clears plain (non-coin) items of a type. Before item components there is no way to exclude items
// carrying plugin data in /clear, so they are left alone there.
async function clearRaw (who, item) {
  if (COMPONENTS) await rc(`clear ${NAMES[who]} minecraft:${item}[!minecraft:custom_data]`)
}

async function waitFor (pred, ms = 8000, step = 150) {
  const deadline = Date.now() + ms
  while (Date.now() < deadline) {
    if (await pred()) return true
    await sleep(step)
  }
  return false
}

function itemText (name, text) {
  if (COMPONENTS) return `minecraft:${name}[minecraft:custom_name={text:"${text}"}]`
  return `minecraft:${name}{display:{Name:'{"text":"${text}"}'}}`
}

// ---- coins -------------------------------------------------------------------------------------

// The currency id a coin carries in its PersistentDataContainer (currencies:currencyid), or null.
function coinId (item) {
  if (!item) return null
  let s
  try { s = JSON.stringify([item.components || null, item.nbt || null]) } catch (e) { return null }
  const at = s.indexOf('currencies:currencyid')
  if (at < 0) return null
  const m = s.slice(at).match(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i)
  return m ? m[0].toLowerCase() : null
}

function invSlots (bot) { return bot.inventory.slots.filter(Boolean) }

// Coins a player holds, by currency id, plus raw (untagged) counts by item name, read from the
// server with /data get (one path at a time, since the full inventory is truncated in replies).
// The client's own view of its inventory can drift from the server's after window clicks, so it
// is only used to find slots to click, never to count.
const COUNT_PATH = COMPONENTS ? 'count' : 'Count'
const ID_PATH = COMPONENTS ? 'components."minecraft:custom_data".PublicBukkitValues."currencies:currencyid"' : 'tag.PublicBukkitValues."currencies:currencyid"'
async function readStack (who, base) {
  const name = (await rc(`data get entity ${NAMES[who]} ${base}.id`)).match(/"minecraft:([a-z0-9_]+)"/)
  if (!name) return null
  const count = (await rc(`data get entity ${NAMES[who]} ${base}.${COUNT_PATH}`)).match(/: (\d+)[bs]?\s*$/)
  const cid = (await rc(`data get entity ${NAMES[who]} ${base}.${ID_PATH}`)).match(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i)
  return { name: name[1], count: count ? Number(count[1]) : 1, id: cid ? cid[0].toLowerCase() : null }
}
async function holdings (who) {
  const coins = {}
  const raw = {}
  const add = (st) => {
    if (!st) return
    if (st.id) coins[st.id] = (coins[st.id] || 0) + st.count
    else raw[st.name] = (raw[st.name] || 0) + st.count
  }
  for (let i = 0; i < 64; i++) {
    const st = await readStack(who, `Inventory[${i}]`)
    if (!st) break
    add(st)
  }
  // The offhand left Inventory for the equipment compound in 1.21.5.
  if (verAtLeast(1, 21, 5)) add(await readStack(who, 'equipment.offhand'))
  return { coins, raw }
}

// Moves one whole stack of currency `id` from one player to an empty hotbar slot of another, on the
// server (copy, then clear the source), so no item entity or client prediction is involved.
async function moveStack (from, to, id, toSlot = 'hotbar.8') {
  const target = typeof to === 'string' ? `entity ${NAMES[to]} ${toSlot}` : `block ${to.x} ${to.y} ${to.z} container.0`
  for (let i = 0; i < 64; i++) {
    const st = await readStack(from, `Inventory[${i}]`)
    if (!st) break
    if (st.id !== id) continue
    const slot = Number(((await rc(`data get entity ${NAMES[from]} Inventory[${i}].Slot`)).match(/: (-?\d+)b/) || [])[1])
    const name = slot >= 0 && slot <= 8 ? `hotbar.${slot}` : (slot >= 9 && slot <= 35 ? `inventory.${slot - 9}` : null)
    if (!name) continue
    await rc(`item replace ${target} from entity ${NAMES[from]} ${name}`)
    await rc(`item replace entity ${NAMES[from]} ${name} with minecraft:air`)
    await sleep(800)
    return st.count
  }
  return 0
}

const coinsOf = async (who, id) => (await holdings(who)).coins[id] || 0
const rawOf = async (who, name) => (await holdings(who)).raw[name] || 0

function groundItems () {
  const seen = new Map()
  for (const bot of Object.values(bots)) {
    if (bot.gone) continue
    for (const e of Object.values(bot.entities)) {
      if (e.name !== 'item' || seen.has(e.uuid || e.id)) continue
      let it = null
      try { it = e.getDroppedItem() } catch (err) {}
      if (it) seen.set(e.uuid || e.id, it)
    }
  }
  return [...seen.values()]
}

async function closeWindows () {
  for (const bot of Object.values(bots)) if (!bot.gone && bot.currentWindow) bot.closeWindow(bot.currentWindow)
  await sleep(1500)
}

// Brings dropped items to Alice so scenarios do not leave coins to despawn.
async function collectGround (to = 'Alice') {
  await rc(`tp @e[type=item] ${to}`)
  await sleep(3000)
}

async function balances (who) {
  const { lines } = await say(who, '/currency balance', /=== Coinpurse Contents ===/, 8000)
  await sleep(700)
  const all = bots[who].log.slice(bots[who].log.length - 60)
  const startIdx = all.lastIndexOf('=== Coinpurse Contents ===')
  const out = {}
  for (const l of (startIdx >= 0 ? all.slice(startIdx + 1) : lines)) {
    const m = l.match(/^(.+): (-?\d+)( \[retired\])?$/)
    if (m) out[m[1].toLowerCase()] = (out[m[1].toLowerCase()] || 0) + Number(m[2])
  }
  return out
}

// Re-reads a balance every ~500 ms until it equals `expected` or `timeoutMs` runs out, and returns the last
// value read. The coinpurse close save is async, so a fixed sleep can read too early under load. Only for
// exact-value checks after a close; never after a crash or kill, which must read the restarted state as-is.
async function balanceSettles (who, key, expected, timeoutMs = 6000) {
  const end = Date.now() + timeoutMs
  let v = (await balances(who))[key]
  while (v !== expected && Date.now() < end) {
    await sleep(500)
    v = (await balances(who))[key]
  }
  return v
}

// /currency info. The rename/description buttons carry the currency id, but are only shown to a
// member of the owning faction whose role may use them, so ids are read as the owner (`who`).
async function info (nameOrId, who = 'ben') {
  const arg = /\s/.test(nameOrId) ? `"${nameOrId}"` : nameOrId
  const { lines, raw } = await say(who, `/currency info ${arg}`, /^Minted: |no currency by that name|More than one|Use the currency's ID|ids?:/i, 8000)
  const header = lines.find(l => /^=== .* ===$/.test(l))
  const minted = lines.find(l => l.startsWith('Minted: '))
  const ids = [...new Set((raw.join(' ').match(UUID) || []).map(s => s.toLowerCase()))]
  const ambiguousIds = [...new Set((lines.join(' ').match(UUID) || []).map(s => s.toLowerCase()))]
  return {
    name: header ? header.slice(4, -4) : null,
    minted: minted ? Number(minted.slice(8)) : null,
    id: header && ids.length ? ids[0] : null,
    ambiguous: !header && ambiguousIds.length > 1 ? ambiguousIds : null,
    lines
  }
}

// Registers every currency now holding `name` (several if a race let two through).
async function register (name, who = 'ben') {
  const r = await info(name, who)
  const found = []
  if (r.id) found.push(r.id)
  if (r.ambiguous) found.push(...r.ambiguous)
  for (const id of found) state.ids[id] = state.ids[id] || name
  saveState()
  return { found, info: r }
}

// How many currencies hold `name` (ignoring case): one when info finds it, the listed ids when it
// reports the name as ambiguous.
async function currencyIdsNamed (name) {
  const { found, info: r } = await register(name)
  if (r.name) return found.length ? found : [`(one currency, id not shown)`]
  return found
}

// ---- conservation invariant --------------------------------------------------------------------

async function snapshot () {
  await closeWindows()
  for (const who of Object.keys(NAMES)) await ensureOnline(who)
  const ids = new Set(Object.keys(state.ids))
  const coinsById = {}
  for (const who of Object.keys(NAMES)) {
    for (const [id, n] of Object.entries((await holdings(who)).coins)) { coinsById[id] = (coinsById[id] || 0) + n; ids.add(id) }
  }
  const groundById = {}
  for (const it of groundItems()) {
    const id = coinId(it)
    if (id) { groundById[id] = (groundById[id] || 0) + it.count; ids.add(id) }
  }
  const infoById = {}
  for (const id of ids) { infoById[id] = await info(id); state.ids[id] = state.ids[id] || infoById[id].name }
  const bal = {}
  for (const who of Object.keys(NAMES)) {
    for (const [name, n] of Object.entries(await balances(who))) bal[name] = (bal[name] || 0) + n
  }
  // Group by current name (balances are listed by name); a name two currencies share is one group.
  const groups = {}
  for (const id of ids) {
    const nm = (infoById[id].name || `<unknown ${id}>`).toLowerCase()
    const g = groups[nm] || (groups[nm] = { name: infoById[id].name || id, ids: [], minted: 0, inventory: 0, ground: 0, balance: bal[nm] || 0 })
    g.ids.push(id)
    g.minted += infoById[id].minted || 0
    g.inventory += coinsById[id] || 0
    g.ground += groundById[id] || 0
  }
  for (const g of Object.values(groups)) { g.ids.sort(); g.delta = g.inventory + g.ground + g.balance - g.minted }
  return groups
}

// Records invariant.<label>. `expect` maps a currency name to the change in its difference the
// scenario is known to cause (e.g. creative-mode copies), which is then reported as KNOWN.
async function invariant (label, opts = {}) {
  let groups
  return check(`invariant.${label}`, { actor: 'harness', command: '(conservation)', known: opts.known }, async () => {
    groups = await snapshot()
    const last = state.lastDelta || {}
    const rows = []
    let ok = true
    for (const g of Object.values(groups)) {
      const key = g.ids.join(',')
      const prev = last[key] != null ? last[key] : (g.ids.length === 1 ? 0 : g.ids.reduce((a, id) => a + (last[id] || 0), 0))
      const change = g.delta - prev
      const allowed = (opts.expect || {})[g.name] || 0
      if (change !== 0) ok = false
      rows.push({ currency: g.name, minted: g.minted, inventory: g.inventory, ground: g.ground, balance: g.balance, delta: g.delta, change, allowed })
    }
    const nextLast = {}
    for (const g of Object.values(groups)) { nextLast[g.ids.join(',')] = g.delta; if (g.ids.length === 1) nextLast[g.ids[0]] = g.delta }
    state.lastDelta = nextLast
    state.invariants = state.invariants || []
    state.invariants.push({ label, boot: BOOT, rows })
    saveState()
    const summary = rows.map(r => `${r.currency}: minted ${r.minted}, held ${r.inventory}+${r.ground} ground+${r.balance} purse = ${r.inventory + r.ground + r.balance} (diff ${r.delta >= 0 ? '+' : ''}${r.delta}, change ${r.change >= 0 ? '+' : ''}${r.change})`).join('; ')
    const knownOnly = !ok && rows.every(r => r.change === r.allowed) && rows.some(r => r.allowed)
    return { pass: ok, detail: summary, data: rows, known: knownOnly ? opts.knownReason : undefined }
  })
}

// ---- inventory windows -------------------------------------------------------------------------

async function openWindow (who, command, ms = 8000) {
  const bot = bots[who]
  if (bot.currentWindow) { bot.closeWindow(bot.currentWindow); await sleep(800) }
  const opened = new Promise((resolve) => {
    const t = setTimeout(() => resolve(null), ms)
    bot.once('windowOpen', (w) => { clearTimeout(t); resolve(w) })
  })
  if (command) await say(who, command, /$^/, 10)
  return opened
}

async function openBlockWindow (who, pos, ms = 8000) {
  const vec3 = require('vec3')
  const bot = bots[who]
  const block = bot.blockAt(vec3(pos.x, pos.y, pos.z))
  if (!block) throw new Error(`no block loaded at ${pos.x} ${pos.y} ${pos.z}`)
  const opened = new Promise((resolve) => { const t = setTimeout(() => resolve(null), ms); bot.once('windowOpen', (w) => { clearTimeout(t); resolve(w) }) })
  await bot.lookAt(block.position.offset(0.5, 0.5, 0.5), true)
  await bot.activateBlock(block)
  const w = await opened
  if (!w) throw new Error(`no window opened for ${block.name} at distance ${bot.entity.position.distanceTo(block.position.offset(0.5, 0.5, 0.5)).toFixed(1)}`)
  return w
}

async function click (bot, slot, button, mode) {
  await bot.clickWindow(slot, button, mode)
  await sleep(200)
}

const topSlots = (w) => w.slots.slice(0, w.inventoryStart).map((s, i) => s && { ...s, slot: i }).filter(Boolean)
const invWinSlots = (w) => w.slots.slice(w.inventoryStart).filter(Boolean)
const emptyInvSlot = (w) => { for (let i = w.inventoryStart; i < w.slots.length; i++) if (!w.slots[i]) return i; return -1 }
const emptyTopSlot = (w) => { for (let i = 0; i < w.inventoryStart; i++) if (!w.slots[i]) return i; return -1 }

// Moves exactly k items from slot `from` to the empty (or same-item) slot `to`: pick up the stack,
// drop one at a time with right clicks, put the rest back.
async function moveSome (bot, from, to, k) {
  await click(bot, from, 0, 0)
  for (let i = 0; i < k; i++) await click(bot, to, 1, 0)
  await click(bot, from, 0, 0)
}

// Takes k coins of currency `id` out of an open coinpurse into the inventory.
async function withdraw (who, w, id, k) {
  const bot = bots[who]
  let left = k
  for (const s of topSlots(w).filter(s => coinId(s) === id)) {
    if (left <= 0) break
    const n = Math.min(left, s.count)
    const to = emptyInvSlot(w)
    if (to < 0) throw new Error('no empty inventory slot')
    await moveSome(bot, s.slot, to, n)
    left -= n
  }
  return k - left
}

// Puts k coins of currency `id` from the inventory into an open coinpurse.
async function deposit (who, w, id, k) {
  const bot = bots[who]
  let left = k
  for (const s of invWinSlots(w).filter(s => coinId(s) === id)) {
    if (left <= 0) break
    const n = Math.min(left, s.count)
    const to = emptyTopSlot(w)
    if (to < 0) throw new Error('no empty coinpurse slot')
    await moveSome(bot, s.slot, to, n)
    left -= n
  }
  return k - left
}

const purseCount = (w, id) => topSlots(w).filter(s => coinId(s) === id).reduce((a, s) => a + s.count, 0)

async function holdItem (who, pred) {
  const bot = bots[who]
  let item
  await waitFor(async () => !!(item = bot.inventory.items().find(pred)), 6000)
  if (!item) return null
  await bot.equip(item, 'hand')
  await sleep(400)
  return item
}

async function ensureOnline (who) {
  const bot = bots[who]
  if (bot && !bot.gone) return bot
  await sleep(1500)
  const b = await connect(who)
  await sleep(2000)
  return b
}

async function rejoin (who) {
  const bot = bots[who]
  if (bot && !bot.gone) { bot.quit(); await waitFor(async () => bot.gone, 8000) }
  await sleep(2500)
  const b = await connect(who)
  await sleep(2500)
  return b
}

// Base position for test blocks, relative to the gathering point (see gather()).
let origin = null
function basePos (dx = 4, dz = 0) {
  const p = origin || bots.ben.entity.position.floored()
  return { x: p.x + dx, y: p.y, z: p.z + dz }
}

// Brings every bot to one point so that each test block is within reach of Alice.
async function gather () {
  const p = bots.ben.entity.position.floored()
  origin = { x: p.x, y: p.y, z: p.z }
  await rc(`tp @a ${p.x + 0.5} ${p.y} ${p.z + 0.5}`)
  await sleep(2000)
}
const at = (p, dx = 0, dy = 0, dz = 0) => `${p.x + dx} ${p.y + dy} ${p.z + dz}`

const id = (name) => Object.keys(state.ids).find(k => state.ids[k] === name)

// ---- phases ------------------------------------------------------------------------------------

async function phaseSetup () {
  state = { ids: {}, lastDelta: null, notes: {} }
  saveState()
  await rc(`op ${NAMES.ben}`)
  for (const who of ['alice', 'mia', 'sam']) await rc(`deop ${NAMES[who]}`)
  for (const name of Object.values(NAMES)) { await rc(`gamemode survival ${name}`); await rc(`clear ${name}`) }
  await cmd('setup.alpha', 'alice', '/f create Alpha', /created|already in a faction|already exists/i)
  await cmd('setup.invite', 'alice', `/f invite ${NAMES.mia}`, /invited|already/i)
  await cmd('setup.join', 'mia', '/f join Alpha', /joined|already a member/i)
  await cmd('setup.beta', 'sam', '/f create Beta', /created|already in a faction|already exists/i)

  for (const [who, item, name] of [['alice', 'gold_nugget', 'Doubloon'], ['alice', 'oak_planks', 'Forge'], ['sam', 'iron_nugget', 'Penny']]) {
    await rc(`clear ${NAMES[who]}`)
    await rc(`give ${NAMES[who]} minecraft:${item} 1`)
    await holdItem(who, i => i.name === item)
    await cmd(`setup.create.${name}`, who, `/currency create ${name} --rename`, /^Currency created\.$/, { ms: 15000 })
    await rc(`clear ${NAMES[who]}`)
    const { found } = await register(name, who)
    await check(`setup.registered.${name}`, { actor: 'Ben', command: `/currency info ${name}` }, async () =>
      ({ pass: found.length === 1, detail: `expected one currency named ${name}, found ${JSON.stringify(found)}` }))
  }

  // Starting stock: Alice 40 Doubloon + 10 Forge, Sam 20 Penny.
  for (const [who, item, name, n] of [['alice', 'gold_nugget', 'Doubloon', 40], ['alice', 'oak_planks', 'Forge', 10], ['sam', 'iron_nugget', 'Penny', 20]]) {
    await rc(`give ${NAMES[who]} minecraft:${item} ${n}`)
    await sleep(600)
    await cmd(`setup.mint.${name}`, who, `/currency mint ${name} ${n}`, new RegExp(`^Minted ${n} x ${name}\\.$`), { ms: 15000 })
  }
  await sleep(1000)
  // Coins carry the currency id, so any currency the info buttons did not reveal is registered from them.
  for (const who of ['alice', 'sam']) {
    for (const cid of Object.keys((await holdings(who)).coins)) {
      if (!state.ids[cid]) { const r = await info(cid); if (r.name) state.ids[cid] = r.name }
    }
  }
  saveState()
  await check('setup.coin-identified', { actor: 'harness', command: '(inventory)' }, async () => {
    const h = (await holdings('alice'))
    return { pass: h.coins[id('Doubloon')] === 40 && h.coins[id('Forge')] === 10, detail: `could not read the currency id from Alice's coins (custom data): ${JSON.stringify(h)}`, data: h }
  })
  // Alice and Sam put part of their stock in the coinpurse, so balances are part of every check.
  for (const [who, name, n] of [['alice', 'Doubloon', 15], ['sam', 'Penny', 8]]) {
    await check(`setup.deposit.${name}`, { actor: NAMES[who], command: `/coinpurse (deposit ${n})` }, async () => {
      const w = await openWindow(who, '/coinpurse')
      if (!w) return { pass: false, detail: 'coinpurse did not open' }
      const moved = await deposit(who, w, id(name), n)
      bots[who].closeWindow(w)
      await sleep(1500)
      const b = await balances(who)
      return { pass: moved === n && b[name.toLowerCase()] === n, detail: `moved ${moved}, balance ${b[name.toLowerCase()]}` }
    })
  }
  await invariant('setup')
}

async function phaseConcurrency () {
  // 1. Two faction owners create the same name in the same tick.
  const raceCreate = async (label, nameA, nameB) => {
    await rc(`clear ${NAMES.alice} minecraft:gold_ingot`); await rc(`clear ${NAMES.sam} minecraft:iron_ingot`)
    await rc(`give ${NAMES.alice} minecraft:gold_ingot 1`); await rc(`give ${NAMES.sam} minecraft:iron_ingot 1`)
    await holdItem('alice', i => i.name === 'gold_ingot'); await holdItem('sam', i => i.name === 'iron_ingot')
    return check(`race.create.${label}`, { actor: 'Alice+Sam', command: `/currency create ${nameA} | ${nameB} (same tick)`, exceptionsInformational: true }, async () => {
      const a0 = bots.alice.log.length; const s0 = bots.sam.log.length
      fire('alice', `/currency create ${nameA} --rename`); fire('sam', `/currency create ${nameB} --rename`)
      await sleep(5000)
      const ids = await currencyIdsNamed(nameA)
      const reply = [...bots.alice.log.slice(a0).map(l => `Alice: ${l}`), ...bots.sam.log.slice(s0).map(l => `Sam: ${l}`)]
      return { pass: ids.length === 1, reply, detail: `${ids.length} currencies now named ${nameA} (ignoring case): ${ids.join(', ')}`, data: { ids } }
    })
  }
  await raceCreate('exact', 'Racer', 'Racer')
  for (let i = 1; i <= 3; i++) await raceCreate(`case-${i}`, `Twin${i}`, `TWIN${i}`)
  await rc(`clear ${NAMES.alice} minecraft:gold_ingot`); await rc(`clear ${NAMES.sam} minecraft:iron_ingot`)

  // 2. Two currencies renamed onto one name in the same tick, and a rename against a create.
  for (const [who, item, name] of [['alice', 'copper_ingot', 'Aster'], ['sam', 'brick', 'Bolt']]) {
    await rc(`give ${NAMES[who]} minecraft:${item} 1`)
    await holdItem(who, i => i.name === item)
    await cmd(`race.setup.${name}`, who, `/currency create ${name} --rename`, /^Currency created\.$|already a currency/i, { ms: 15000 })
    await register(name, who)
    await rc(`clear ${NAMES[who]} minecraft:${item}`)
  }
  const aster = id('Aster'); const bolt = id('Bolt')
  const rounds = [['exact', 'Dup1', 'Dup1'], ['exact', 'Dup2', 'Dup2'], ['case', 'Dup3', 'DUP3'], ['case', 'Dup4', 'dup4']]
  for (const [kind, a, b] of rounds) {
    await check(`race.rename.${kind}.${a}`, { actor: 'Alice+Sam', command: `/currency rename <Aster> ${a} | /currency rename <Bolt> ${b} (same tick)`, exceptionsInformational: true }, async () => {
      const a0 = bots.alice.log.length; const s0 = bots.sam.log.length
      fire('alice', `/currency rename ${aster} ${a}`); fire('sam', `/currency rename ${bolt} ${b}`)
      await sleep(4000)
      const ids = await currencyIdsNamed(a)
      const reply = [...bots.alice.log.slice(a0).map(l => `Alice: ${l}`), ...bots.sam.log.slice(s0).map(l => `Sam: ${l}`)]
      return { pass: ids.length <= 1, reply, detail: `${ids.length} currencies now named ${a} (ignoring case)`, data: { ids } }
    })
  }
  for (const [i, nameB] of [[1, 'Mix1'], [2, 'MIX2'], [3, 'mix3']]) {
    await rc(`give ${NAMES.sam} minecraft:brick 1`)
    await holdItem('sam', it => it.name === 'brick')
    await check(`race.rename-vs-create.${i}`, { actor: 'Alice+Sam', command: `/currency rename <Aster> Mix${i} | /currency create ${nameB} (same tick)`, exceptionsInformational: true }, async () => {
      const a0 = bots.alice.log.length; const s0 = bots.sam.log.length
      fire('alice', `/currency rename ${aster} Mix${i}`); fire('sam', `/currency create ${nameB} --rename`)
      await sleep(5000)
      const ids = await currencyIdsNamed(`Mix${i}`)
      const reply = [...bots.alice.log.slice(a0).map(l => `Alice: ${l}`), ...bots.sam.log.slice(s0).map(l => `Sam: ${l}`)]
      return { pass: ids.length <= 1, reply, detail: `${ids.length} currencies now named Mix${i} (ignoring case)`, data: { ids } }
    })
    await rc(`clear ${NAMES.sam} minecraft:brick`)
  }
  await sleep(1500)

  // 3. Mint spam: Alice and Sam each send 8 mints at once (two currencies, one lock).
  const dbl = id('Doubloon'); const pny = id('Penny')
  await rc(`give ${NAMES.alice} minecraft:gold_nugget 8`); await rc(`give ${NAMES.sam} minecraft:iron_nugget 8`)
  await sleep(1000)
  await check('race.mint-spam', { actor: 'Alice+Sam', command: '8 x /currency mint 1 each, unthrottled', exceptionsInformational: false }, async () => {
    const before = { d: (await info(dbl)).minted, p: (await info(pny)).minted, ac: await coinsOf('alice', dbl), sc: await coinsOf('sam', pny), ar: await rawOf('alice', 'gold_nugget'), sr: await rawOf('sam', 'iron_nugget') }
    for (let i = 0; i < 8; i++) { fire('alice', '/currency mint Doubloon 1'); fire('sam', '/currency mint Penny 1') }
    await sleep(8000)
    for (const who of ['alice', 'sam']) await ensureOnline(who)
    const after = { d: (await info(dbl)).minted, p: (await info(pny)).minted, ac: await coinsOf('alice', dbl), sc: await coinsOf('sam', pny), ar: await rawOf('alice', 'gold_nugget'), sr: await rawOf('sam', 'iron_nugget') }
    const dm = after.d - before.d; const pm = after.p - before.p
    const ok = dm === after.ac - before.ac && pm === after.sc - before.sc && dm === before.ar - after.ar && pm === before.sr - after.sr && dm === 8 && pm === 8
    return { pass: ok, detail: `Doubloon minted +${dm}, Alice coins +${after.ac - before.ac}, raw -${before.ar - after.ar}; Penny minted +${pm}, Sam coins +${after.sc - before.sc}, raw -${before.sr - after.sr}`, data: { before, after } }
  })
  await invariant('mint-spam')

  // 4. Coinpurse open + mint + rename sent in the same tick, coins moved while it is open.
  await rc(`give ${NAMES.alice} minecraft:gold_nugget 3`)
  await sleep(800)
  await check('race.purse-mint-rename', { actor: NAMES.alice, command: '/coinpurse + /currency mint Doubloon 3 + /currency rename Doubloon Doubloon2 (same tick)' }, async () => {
    const bot = bots.alice
    const a0 = bot.log.length
    const opened = new Promise((resolve) => { const t = setTimeout(() => resolve(null), 8000); bot.once('windowOpen', (w) => { clearTimeout(t); resolve(w) }) })
    fire('alice', '/coinpurse'); fire('alice', '/currency mint Doubloon 3'); fire('alice', `/currency rename ${dbl} Doubloon2`)
    const w = await opened
    if (!w) return { pass: false, detail: 'coinpurse did not open', reply: bot.log.slice(a0) }
    await sleep(1500)
    await deposit('alice', w, dbl, 2)
    await withdraw('alice', w, dbl, 5)
    bot.closeWindow(w)
    fire('alice', '/coinpurse')
    await sleep(2500)
    if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
    await sleep(1500)
    return { pass: true, reply: bot.log.slice(a0), detail: 'see the invariant check that follows' }
  })
  await say('alice', `/currency rename ${dbl} Doubloon`, /changed from|already|no currency/i)
  await invariant('purse-mint-rename')

  // 5. Coinpurse closed and reopened at once, repeatedly, with coins taken out each time.
  await check('race.purse-reopen-spam', { actor: NAMES.alice, command: '/coinpurse x3 straight after closing it, 4 rounds' }, async () => {
    const bot = bots.alice
    const a0 = bot.log.length
    for (let round = 0; round < 4; round++) {
      const w = await openWindow('alice', '/coinpurse')
      if (!w) continue
      await withdraw('alice', w, dbl, 1)
      bot.closeWindow(w)
      fire('alice', '/coinpurse'); fire('alice', '/coinpurse'); fire('alice', '/coinpurse')
      await sleep(1500)
      if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
      await sleep(1200)
    }
    const replies = bot.log.slice(a0)
    return { pass: true, reply: replies, detail: `${replies.filter(l => /still being saved/.test(l)).length} "still being saved", ${replies.filter(l => /already open/.test(l)).length} "already open"` }
  })
  await invariant('purse-reopen-spam')
}

// Names one item in an anvil: moves one matching item into the first slot, sends the new name,
// and shift-clicks the result if one is offered. Returns whether a result was offered.
async function anvilRename (who, pos, pred, name) {
  const bot = bots[who]
  const w = await openBlockWindow(who, pos)
  const src = w.slots.find((s, i) => s && i >= w.inventoryStart && pred(s))
  if (!src) { bot.closeWindow(w); throw new Error('no item to rename') }
  await moveSome(bot, src.slot, 0, 1)
  bot._client.write('name_item', { name })
  await sleep(1200)
  const result = w.slots[2]
  if (result) await click(bot, 2, 0, 1)
  await sleep(600)
  bot.closeWindow(w)
  return !!result
}

async function phaseItems () {
  const dbl = id('Doubloon'); const forge = id('Forge')
  await gather()
  const base = basePos(4, 0)

  // 1. A nugget named like the coin (what an anvil can make) put into the coinpurse by Sam.
  await rc(`give ${NAMES.sam} ${itemText('gold_nugget', 'Doubloon')} 5`)
  await sleep(800)
  await check('items.counterfeit-named', { actor: NAMES.sam, command: '/coinpurse (deposit 5 nuggets named "Doubloon")' }, async () => {
    const b0 = (await balances('sam')).doubloon || 0
    const w = await openWindow('sam', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse did not open' }
    const fake = invWinSlots(w).find(s => s.name === 'gold_nugget')
    if (!fake) { bots.sam.closeWindow(w); return { pass: false, detail: 'no named nugget to deposit' } }
    await click(bots.sam, fake.slot, 0, 1)
    bots.sam.closeWindow(w)
    await sleep(2000)
    await collectGround('Sam')
    const b1 = (await balances('sam')).doubloon || 0
    // Dropped at Sam's feet, they may be picked up by whoever stands closest, so every player counts.
    let back = 0
    for (const who of Object.keys(NAMES)) back += await rawOf(who, 'gold_nugget')
    return { pass: b1 === b0 && back === 5, detail: `Doubloon balance ${b0} -> ${b1}; ${back}/5 named nuggets handed back (to any player)` }
  })
  for (const who of Object.keys(NAMES)) await clearRaw(who, 'gold_nugget')

  // 2. A real anvil: renaming a coin (must be refused) and naming a raw nugget "Doubloon".
  await rc(`setblock ${at(base)} minecraft:anvil`)
  await rc(`xp add ${NAMES.alice} 30 levels`)
  await rc(`give ${NAMES.alice} minecraft:gold_nugget 2`)
  await sleep(800)
  await check('items.anvil-rename-coin', { actor: NAMES.alice, command: '(anvil) rename a Doubloon coin' }, async () => {
    const c0 = await coinsOf('alice', dbl)
    const offered = await anvilRename('alice', base, (s) => coinId(s) === dbl, 'Fake')
    await sleep(1500)
    const c1 = await coinsOf('alice', dbl)
    const fakeNamed = bots.alice.inventory.items().some(i => coinId(i) === dbl && JSON.stringify(i.components || i.nbt || '').includes('Fake'))
    if (!fakeNamed) return { pass: c1 === c0, detail: `rename refused; coins ${c0} -> ${c1}`, data: { renamed: false } }
    // The anvil renamed the coin: it must still count as a coin (identified by its stored id).
    const b0 = (await balances('alice')).doubloon
    const w = await openWindow('alice', '/coinpurse')
    const renamedCoin = w && invWinSlots(w).find(x => coinId(x) === dbl && JSON.stringify(x.components || x.nbt || '').includes('Fake'))
    if (renamedCoin) await moveSome(bots.alice, renamedCoin.slot, emptyTopSlot(w), 1)
    if (w) bots.alice.closeWindow(w)
    await sleep(2000); await collectGround()
    const b1 = await balanceSettles('alice', 'doubloon', b0 + 1)
    return { pass: c1 === c0 && b1 === b0 + 1, detail: `anvil renamed a coin to "Fake"; coins ${c0} -> ${c1}; depositing it moved the balance ${b0} -> ${b1} (counted as a coin: ${b1 === b0 + 1})`, data: { renamed: true, counted: b1 === b0 + 1 } }
  })
  await check('items.anvil-forge', { actor: NAMES.alice, command: '(anvil) name a raw nugget "Doubloon", deposit it' }, async () => {
    const offered = await anvilRename('alice', base, (s) => s.name === 'gold_nugget' && !coinId(s), 'Doubloon')
    if (!offered) return { pass: false, detail: 'the anvil offered no result for naming a raw nugget' }
    await sleep(1500)
    const b0 = (await balances('alice')).doubloon
    const w = await openWindow('alice', '/coinpurse')
    const forged = invWinSlots(w).find(s => s.name === 'gold_nugget' && !coinId(s) && JSON.stringify(s.components || s.nbt || '').includes('Doubloon'))
    if (!forged) { bots.alice.closeWindow(w); return { pass: false, detail: 'anvil produced no named nugget' } }
    await click(bots.alice, forged.slot, 0, 1)
    bots.alice.closeWindow(w); await sleep(2000)
    await collectGround()
    const b1 = (await balances('alice')).doubloon
    return { pass: b1 === b0, detail: `Doubloon balance ${b0} -> ${b1} after depositing an anvil-named nugget` }
  })
  await rc(`setblock ${at(base)} minecraft:air`)
  await clearRaw('alice', 'gold_nugget')

  // 3. Crafting table: 9 Doubloon coins into a gold ingot.
  await rc(`setblock ${at(base)} minecraft:crafting_table`)
  await sleep(800)
  await check('items.crafting-table', { actor: NAMES.alice, command: '(crafting table) 9 coins -> gold ingot' }, async () => {
    const vec3 = require('vec3')
    const mcData = require('minecraft-data')(bots.alice.version)
    const table = bots.alice.blockAt(vec3(base.x, base.y, base.z))
    const c0 = await coinsOf('alice', dbl)
    const recipe = bots.alice.recipesFor(mcData.itemsByName.gold_ingot.id, null, 1, table).find(r => (r.delta || []).some(d => d.id === mcData.itemsByName.gold_nugget.id))
    if (!recipe) return { pass: false, detail: 'no nugget -> ingot recipe offered for the coins' }
    let err = null
    try { await Promise.race([bots.alice.craft(recipe, 1, table), sleep(8000).then(() => { throw new Error('timeout') })]) } catch (e) { err = e.message }
    await closeWindows()
    const c1 = await coinsOf('alice', dbl)
    const ingots = await rawOf('alice', 'gold_ingot')
    return { pass: ingots === 0 && c1 === c0, detail: `coins ${c0} -> ${c1}, gold ingots ${ingots}${err ? ` (craft: ${err})` : ''}` }
  })
  await rc(`setblock ${at(base)} minecraft:air`)
  await rc(`clear ${NAMES.alice} minecraft:gold_ingot`)

  // 4. Crafter block fed by a hopper, powered by redstone (no player in the crafting window).
  if (HAS_CRAFTER) {
    const cp = basePos(4, 3)
    // Facing east, so a crafted item is ejected into the world rather than into the hopper.
    await rc(`setblock ${at(cp)} minecraft:crafter[orientation=east_up]`)
    await rc(`setblock ${at(cp, 0, 1)} minecraft:hopper[facing=down]`)
    await sleep(500)
    await check('items.crafter', { actor: NAMES.alice, command: '(crafter) 9 coins via hopper, then a redstone pulse' }, async () => {
      const c0 = await coinsOf('alice', dbl)
      const hp = { x: cp.x, y: cp.y + 1, z: cp.z }
      const moved = await moveStack('alice', hp, dbl)
      if (moved < 9) return { pass: false, detail: `only ${moved} coins in one stack; 9 are needed` }
      await sleep(9000)
      const inside = await rc(`data get block ${at(cp)} Items`)
      await rc(`setblock ${at(cp, 1)} minecraft:redstone_block`)
      await sleep(2000)
      await rc(`setblock ${at(cp, 1)} minecraft:air`)
      await rc(`setblock ${at(cp, 0, 1)} minecraft:air destroy`)
      await rc(`setblock ${at(cp)} minecraft:air destroy`)
      await collectGround()
      const ingots = await rawOf('alice', 'gold_ingot') + groundItems().filter(i => i.name === 'gold_ingot').reduce((a, i) => a + i.count, 0)
      const c1 = await coinsOf('alice', dbl)
      return { pass: ingots === 0 && c1 === c0, detail: `crafter held ${(inside.match(/count: ?\d+/g) || []).length} stack(s) before the pulse; gold ingots produced ${ingots}; Alice coins ${c0} -> ${c1}`, reply: [inside.slice(0, 300)] }
    })
    await rc(`clear ${NAMES.alice} minecraft:gold_ingot`)
    await rc('kill @e[type=item,nbt={Item:{id:"minecraft:gold_ingot"}}]')
  } else {
    note('items.crafter', `not run: no crafter block on ${VERSION}`)
  }

  // 5. A hopper feeding Forge coins (oak planks, a fuel) into a furnace.
  const fp = basePos(4, -3)
  await rc(`setblock ${at(fp)} minecraft:furnace`)
  await rc(`setblock ${at(fp, 0, 1)} minecraft:hopper[facing=down]`)
  await sleep(500)
  await check('items.hopper-furnace', { actor: NAMES.alice, command: '(hopper -> furnace) 3 Forge coins' }, async () => {
    const moved = await moveStack('alice', { x: fp.x, y: fp.y + 1, z: fp.z }, forge)
    if (!moved) return { pass: false, detail: 'Alice has no Forge coin' }
    await sleep(6000)
    const furnace = await rc(`data get block ${at(fp)} Items`)
    const hopper = await rc(`data get block ${at(fp, 0, 1)} Items`)
    await rc(`setblock ${at(fp, 0, 1)} minecraft:air destroy`)
    await rc(`setblock ${at(fp)} minecraft:air destroy`)
    await collectGround()
    const inFurnace = /oak_planks/.test(furnace)
    return { pass: !inFurnace, detail: `furnace: ${furnace.slice(0, 160)}; hopper: ${hopper.slice(0, 120)}` }
  })

  // 6. Placing a Forge coin (a block item).
  await check('items.place-coin-block', { actor: NAMES.alice, command: '(place) a Forge coin' }, async () => {
    const vec3 = require('vec3')
    const c0 = await coinsOf('alice', forge)
    const held = await holdItem('alice', i => coinId(i) === forge)
    if (!held) return { pass: false, detail: 'Alice has no Forge coin' }
    const p = basePos(2, 2)
    const ground = bots.alice.blockAt(vec3(p.x, p.y - 1, p.z))
    let err = null
    try { await bots.alice.placeBlock(ground, vec3(0, 1, 0)) } catch (e) { err = e.message }
    await sleep(1500)
    const placed = bots.ben.blockAt(vec3(p.x, p.y, p.z))
    const c1 = await coinsOf('alice', forge)
    await rc(`setblock ${at(p)} minecraft:air`)
    return { pass: (!placed || placed.name !== 'oak_planks') && c1 === c0, detail: `block now ${placed && placed.name}; Forge coins ${c0} -> ${c1}${err ? ` (place: ${err})` : ''}` }
  })
  await invariant('items-blocks')

  // 7. Number-key and offhand swaps into the coinpurse, a coin swapped out to the offhand, and a
  //    coin dropped out of the purse with Q.
  await rc(`item replace entity ${NAMES.alice} hotbar.8 with minecraft:dirt 3`)
  await rc(`item replace entity ${NAMES.alice} weapon.offhand with minecraft:cobblestone 2`)
  await rc(`item replace entity ${NAMES.alice} hotbar.7 with minecraft:sand 4`)
  await rc(`item replace entity ${NAMES.alice} hotbar.6 with minecraft:gravel 2`)
  await sleep(1000)
  await check('items.swap-into-purse', { actor: NAMES.alice, command: '/coinpurse: shift-click, number key 9, offhand (F), drag of non-coins; coin out to offhand; Q on a coin' }, async () => {
    const bot = bots.alice
    const w = await openWindow('alice', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse did not open' }
    const steps = []
    const entered = {}
    const tryClick = async (label, slot, button, mode) => { try { await click(bot, slot, button, mode); steps.push(`${label}: ok`) } catch (e) { steps.push(`${label}: ${e.message}`) } }
    const purseHas = async (name) => { await sleep(600); return topSlots(bot.currentWindow || w).some(x => x.name === name) }
    // shift-click sand from the inventory
    const sand = invWinSlots(w).find(x => x.name === 'sand')
    if (sand) await tryClick('shift-click sand', sand.slot, 0, 1)
    entered.shiftClick = await purseHas('sand')
    let s = emptyTopSlot(w); await tryClick('hotbar 9 -> purse', s, 8, 2)
    entered.numberKey = await purseHas('dirt')
    s = emptyTopSlot(w); await tryClick('offhand -> purse', s, 40, 2)
    entered.offhandSwap = await purseHas('cobblestone')
    // drag gravel across two empty coinpurse slots (mode 5: start, add, add, end)
    const gravel = invWinSlots(w).find(x => x.name === 'gravel')
    if (gravel) {
      await tryClick('pick up gravel', gravel.slot, 0, 0)
      const e1 = emptyTopSlot(w)
      try {
        await bot.clickWindow(-999, 0, 5); await bot.clickWindow(e1, 1, 5); await bot.clickWindow(e1 + 1, 1, 5); await bot.clickWindow(-999, 2, 5)
        steps.push('drag gravel: ok')
      } catch (e) { steps.push(`drag gravel: ${e.message}`) }
      entered.drag = await purseHas('gravel')
      // whatever is left on the cursor goes back to an empty inventory slot
      const back = emptyInvSlot(w); if (back >= 0) await tryClick('put cursor back', back, 0, 0)
    }
    await sleep(500)
    const coinSlot = topSlots(w).find(x => coinId(x) === dbl)
    if (coinSlot) await tryClick('coin -> offhand', coinSlot.slot, 40, 2)
    const coinSlot2 = topSlots(w).find(x => coinId(x) === dbl)
    if (coinSlot2) await tryClick('Q on coin', coinSlot2.slot, 0, 4)
    await sleep(500)
    bot.closeWindow(w)
    await sleep(2500)
    await collectGround()
    const dirt = await rawOf('alice', 'dirt'); const cobble = await rawOf('alice', 'cobblestone'); const sandN = await rawOf('alice', 'sand'); const gravelN = await rawOf('alice', 'gravel')
    for (const [k, label] of [['offhandSwap', 'offhand -> purse'], ['drag', 'drag gravel']]) {
      if (steps.some(x => x.startsWith(label) && !x.endsWith(': ok'))) delete entered[k]
    }
    const notRun = ['offhandSwap', 'drag'].filter(k => !(k in entered))
    const refused = Object.entries(entered).filter(([, v]) => !v).map(([k]) => k)
    const accepted = Object.entries(entered).filter(([, v]) => v).map(([k]) => k)
    return { pass: dirt === 3 && cobble === 2 && sandN === 4 && gravelN === 2, detail: `non-coins kept out of the coinpurse: ${refused.join(', ') || 'none'}; accepted into it (handed back on close): ${accepted.join(', ') || 'none'}; not exercised (mineflayer cannot send the click): ${notRun.join(', ') || 'none'}; after closing: dirt ${dirt}/3, cobblestone ${cobble}/2, sand ${sandN}/4, gravel ${gravelN}/2; steps: ${steps.join('; ')}`, data: entered }
  })
  for (const it of ['dirt', 'cobblestone', 'sand', 'gravel']) await rc(`clear ${NAMES.alice} minecraft:${it}`)
  await invariant('items-swaps')
}

// Right-click uses, a map coin through the cartography table, and coin names after a rename (#182).
async function phaseUses () {
  const vec3 = require('vec3')
  await gather()
  // Creates a currency for Alpha from `item` and mints `n` of it.
  const makeCurrency = async (name, item, n, holdPred, giveFirst = true) => {
    if (giveFirst) await give('alice', item, 1)
    const held = await holdItem('alice', holdPred || (i => i.name === item && !coinId(i)))
    if (!held) return null
    await cmd(`uses.create.${name}`, 'alice', `/currency create ${name} --rename`, /^Currency created\.$/, { ms: 15000 })
    await clearRaw('alice', item)
    await give('alice', item, n)
    await cmd(`uses.mint.${name}`, 'alice', `/currency mint ${name} ${n}`, new RegExp(`^Minted ${n} x ${name}\\.$`), { ms: 15000 })
    await sleep(800)
    const cid = Object.keys((await holdings('alice')).coins).find(k => !state.ids[k])
    if (cid) { state.ids[cid] = name; saveState() }
    return cid
  }

  // 1. Eating a coin (an apple currency).
  const pip = await makeCurrency('Pip', 'apple', 3)
  if (pip) {
    // Peaceful refills hunger at once, so the difficulty is raised while Alice gets hungry.
    await rc('difficulty easy')
    await rc(`effect give ${NAMES.alice} minecraft:hunger 8 255`)
    await sleep(8500)
    await check('uses.eat-coin', { actor: NAMES.alice, command: '(eat) a Pip coin (apple)' }, async () => {
      const c0 = await coinsOf('alice', pip)
      await holdItem('alice', i => coinId(i) === pip)
      let err = null
      try { await Promise.race([bots.alice.consume(), sleep(6000).then(() => { throw new Error('not eaten within 6 s') })]) } catch (e) { err = e.message }
      bots.alice.deactivateItem()
      await sleep(1000)
      const c1 = await coinsOf('alice', pip)
      return { pass: c1 === c0, detail: `Pip coins ${c0} -> ${c1}${err ? ` (${err})` : ''}` }
    })
    await rc('difficulty peaceful')
    // 2. A composter fed a coin by right-click.
    const cp = basePos(4, 6)
    await rc(`setblock ${at(cp)} minecraft:composter`)
    await sleep(500)
    await check('uses.composter', { actor: NAMES.alice, command: '(right-click a composter) with a Pip coin' }, async () => {
      const c0 = await coinsOf('alice', pip)
      await holdItem('alice', i => coinId(i) === pip)
      for (let i = 0; i < 2; i++) { try { await bots.alice.activateBlock(bots.alice.blockAt(vec3(cp.x, cp.y, cp.z))) } catch (e) {} await sleep(400) }
      await sleep(800)
      const c1 = await coinsOf('alice', pip)
      return { pass: c1 === c0, detail: `Pip coins ${c0} -> ${c1}` }
    })
    await rc(`setblock ${at(cp)} minecraft:air`)
  }

  // 3. Throwing a coin (a snowball currency).
  const flake = await makeCurrency('Flake', 'snowball', 2)
  if (flake) {
    await check('uses.throw-coin', { actor: NAMES.alice, command: '(right-click) throw a Flake coin (snowball)' }, async () => {
      const c0 = await coinsOf('alice', flake)
      await holdItem('alice', i => coinId(i) === flake)
      bots.alice.activateItem(); await sleep(300); bots.alice.deactivateItem()
      await sleep(1500)
      const c1 = await coinsOf('alice', flake)
      return { pass: c1 === c0, detail: `Flake coins ${c0} -> ${c1}` }
    })
  }

  // 4. A map coin copied in the cartography table. The map is made by using an empty map, so that
  //    its map data exists and the table offers a copy.
  await give('alice', 'map', 1)
  await holdItem('alice', i => i.name === 'map')
  bots.alice.activateItem(); await sleep(500); bots.alice.deactivateItem()
  await sleep(1500)
  const chart = await makeCurrency('Chart', 'filled_map', 2, i => i.name === 'filled_map' && !coinId(i), false)
  if (chart) {
    const tp = basePos(3, -2)
    await rc(`setblock ${at(tp)} minecraft:cartography_table`)
    await give('alice', 'map', 1)
    await sleep(500)
    await check('uses.cartography-copy', { actor: NAMES.alice, command: '(cartography table) a Chart coin + an empty map' }, async () => {
      const c0 = await coinsOf('alice', chart)
      const w = await openBlockWindow('alice', tp)
      const coin = w.slots.find((x, i) => x && i >= w.inventoryStart && coinId(x) === chart)
      const blank = w.slots.find((x, i) => x && i >= w.inventoryStart && x.name === 'map')
      if (!coin || !blank) { bots.alice.closeWindow(w); return { pass: false, detail: `missing ${coin ? '' : 'coin '}${blank ? '' : 'empty map'}` } }
      await moveSome(bots.alice, coin.slot, 0, 1)
      await moveSome(bots.alice, blank.slot, 1, 1)
      await sleep(1000)
      const result = w.slots[2]
      if (result) await click(bots.alice, 2, 0, 1)
      await sleep(800)
      bots.alice.closeWindow(w)
      await sleep(1500)
      await collectGround()
      const c1 = await coinsOf('alice', chart)
      return { pass: c1 === c0, detail: `result offered: ${result ? `${result.name} x${result.count}` : 'none'}; Chart coins ${c0} -> ${c1}` }
    })
    await rc(`setblock ${at(tp)} minecraft:air destroy`)
    await collectGround()
  } else {
    note('uses.cartography-copy', 'not run: could not make the map currency')
  }
  await invariant('uses')

  // 5. Coin names after /currency rename (#182). Main keeps the old display name by design (see
  //    USER_GUIDE.md); this records what the jar under test does, and that the coins still count.
  const forge = id('Forge')
  await check('uses.rename-coin-names', { actor: NAMES.alice, command: '/currency rename Forge Anvilcoin; inspect coins; rename back' }, async () => {
    const owner = bots.alice
    const named = (txt) => owner.inventory.items().filter(i => coinId(i) === forge).every(i => JSON.stringify(i.components || i.nbt || '').includes(txt))
    const ren = await say('ben', `/currency rename ${forge} Anvilcoin`, /changed from/i, 8000)
    await sleep(2000)
    const updated = named('Anvilcoin')
    const w = await openWindow('alice', '/coinpurse')
    if (w) bots.alice.closeWindow(w)
    await sleep(1500)
    await say('ben', `/currency rename ${forge} Forge`, /changed from/i, 8000)
    await sleep(2000)
    const restored = named('Forge')
    return { pass: ren.matched, detail: `held coins renamed to the new name: ${updated}; renamed back afterwards: ${restored}`, data: { updated, restored } }
  })
  await invariant('rename-coin-names')
}

async function phaseMembers () {
  const dbl = id('Doubloon')
  // Mia gets 6 coins from Alice and puts 5 in her coinpurse.
  await check('members.mia-balance', { actor: NAMES.mia, command: '(a stack of Alice\'s coins moved to Mia; Mia deposits 5)' }, async () => {
    const n = await moveStack('alice', 'mia', dbl)
    if (n < 6) return { pass: false, detail: `moved a stack of ${n} coins to Mia; 6 or more are needed` }
    const w = await openWindow('mia', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse did not open' }
    await deposit('mia', w, dbl, 5)
    bots.mia.closeWindow(w); await sleep(1500)
    const b = { doubloon: await balanceSettles('mia', 'doubloon', 5) }
    const carrying = await coinsOf('mia', dbl)
    return { pass: b.doubloon === 5 && carrying === n - 5, detail: `Mia got ${n}; balance ${b.doubloon}, carrying ${carrying}` }
  })
  await cmd('members.kick', 'alice', `/f kick ${NAMES.mia}`, /Kicked Mia|not in your faction/i)
  await check('members.kicked-keeps-balance', { actor: NAMES.mia, command: '/currency balance; /coinpurse (withdraw 2)' }, async () => {
    const b = await balances('mia')
    const w = await openWindow('mia', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse did not open after the kick' }
    const inPurse = purseCount(w, dbl)
    await withdraw('mia', w, dbl, 2)
    bots.mia.closeWindow(w); await sleep(1500)
    const b2 = { doubloon: await balanceSettles('mia', 'doubloon', 3) }
    return { pass: b.doubloon === 5 && inPurse === 5 && b2.doubloon === 3, detail: `balance after kick ${b.doubloon}, purse showed ${inPurse}, after withdrawing 2: ${b2.doubloon}` }
  })
  await give('mia', 'gold_nugget', 1)
  await cmd('members.kicked-cannot-mint', 'mia', '/currency mint Doubloon 1', /permission|faction/i)
  await cmd('members.reinvite', 'alice', `/f invite ${NAMES.mia}`, /invited|already/i)
  await cmd('members.rejoin', 'mia', '/f join Alpha', /joined|already a member/i)
  await cmd('members.leave', 'mia', '/f leave', /You left your faction/i)
  await check('members.left-keeps-balance', { actor: NAMES.mia, command: '/currency balance' }, async () => {
    const b = await balances('mia')
    return { pass: b.doubloon === 3, detail: `balance after leaving ${b.doubloon} (expected 3)` }
  })
  await clearRaw('mia', 'gold_nugget')
  await invariant('members-kick-leave')

  // A sole member leaving disbands the faction: are its currencies retired as /f disband retires them?
  await cmd('members.gamma', 'mia', '/f create Gamma', /created|already/i)
  await rc(`give ${NAMES.mia} minecraft:flint 4`)
  await holdItem('mia', i => i.name === 'flint')
  await cmd('members.gamma-currency', 'mia', '/currency create Shard --rename', /^Currency created\.$/, { ms: 15000 })
  await register('Shard', 'mia')
  await cmd('members.gamma-mint', 'mia', '/currency mint Shard 3', /^Minted 3 x Shard\.$/, { ms: 15000 })
  await cmd('members.gamma-leave', 'mia', '/f leave', /You left your faction|disband/i)
  await sleep(1500)
  await check('members.leave-disband-retires', { actor: NAMES.ben, command: '/currency list retired' }, async () => {
    const { lines } = await say('ben', '/currency list retired', /Shard|no currencies|Invalid page/i, 6000)
    const retired = lines.some(l => /Shard/.test(l))
    const { lines: fl } = await say('ben', '/f info Gamma', /Gamma|no faction|not found/i, 5000)
    return { pass: retired, reply: [...lines, ...fl], detail: retired ? undefined : 'Gamma was disbanded by its last member leaving, but its currency Shard was not retired' }
  })
  await invariant('members-leave-disband')
}

async function give (who, item, n) { await rc(`give ${NAMES[who]} minecraft:${item} ${n}`); await sleep(700) }

async function phaseDisconnect () {
  const dbl = id('Doubloon')
  // 1. Disconnect with the coinpurse open, coins taken out and more on the cursor.
  await check('lifecycle.disconnect-purse-open', { actor: NAMES.alice, command: '/coinpurse, withdraw 4, pick up a stack, disconnect' }, async () => {
    const w = await openWindow('alice', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse did not open' }
    const before = purseCount(w, dbl)
    await withdraw('alice', w, dbl, 4)
    const s = topSlots(w).find(x => coinId(x) === dbl)
    if (s) await click(bots.alice, s.slot, 1, 0) // half the stack onto the cursor
    await sleep(300)
    bots.alice.quit()
    await rejoin('alice')
    const b = (await balances('alice')).doubloon
    return { pass: b != null && b <= before - 4, detail: `purse held ${before}; balance after rejoining ${b}` }
  })
  await invariant('disconnect-purse-open')

  // 2. Quit straight after /currency mint, at several delays.
  const attempts = []
  for (const delay of [0, 20, 50, 80, 120, 200]) {
    await give('alice', 'gold_nugget', 4)
    const raw0 = await rawOf('alice', 'gold_nugget'); const c0 = await coinsOf('alice', dbl); const m0 = (await info(dbl)).minted; const p0 = (await balances('alice')).doubloon || 0
    fire('alice', '/currency mint Doubloon 4')
    await sleep(delay)
    bots.alice.quit()
    await rejoin('alice')
    await sleep(1000)
    const raw1 = await rawOf('alice', 'gold_nugget'); const c1 = await coinsOf('alice', dbl); const m1 = (await info(dbl)).minted; const p1 = (await balances('alice')).doubloon || 0
    // Coins for a player who left before they could be handed over may be credited to the coinpurse instead.
    attempts.push({ delay, rawSpent: raw0 - raw1, coinsGained: c1 - c0 + (p1 - p0), toPurse: p1 - p0, mintedAdded: m1 - m0 })
    await clearRaw('alice', 'gold_nugget')
  }
  await check('lifecycle.quit-after-mint', { actor: NAMES.alice, command: '/currency mint Doubloon 4, then disconnect after 0-200 ms' }, async () => {
    const bad = attempts.filter(a => a.coinsGained !== a.mintedAdded || (a.mintedAdded > 0 && a.rawSpent !== a.mintedAdded) || (a.mintedAdded === 0 && a.rawSpent !== 0))
    return { pass: bad.length === 0, detail: attempts.map(a => `${a.delay}ms: raw -${a.rawSpent}, coins +${a.coinsGained}${a.toPurse ? ` (${a.toPurse} to the coinpurse)` : ''}, minted +${a.mintedAdded}`).join('; '), data: attempts }
  })
  await invariant('quit-after-mint')

  // 3. Move coins between the coinpurse and the inventory, quit within ~200 ms (before the 1 s delayed
  // sync save) and rejoin at once. The delayed save must be skipped for the stale session and the
  // close-on-quit save must cover the change: inventory coins + balance stay equal, nothing doubles.
  await check('lifecycle.quit-inside-sync-window', { actor: NAMES.alice, command: '/coinpurse, withdraw 2, deposit 1, quit within 200 ms, rejoin at once' }, async () => {
    const rounds = []
    for (const delay of [50, 200]) {
      const w = await openWindow('alice', '/coinpurse')
      if (!w) return { pass: false, detail: 'coinpurse did not open' }
      const purse0 = purseCount(w, dbl)
      if (purse0 < 3) return { pass: false, detail: `purse held only ${purse0} Doubloon, need 3` }
      const inv0 = await coinsOf('alice', dbl)
      const total0 = inv0 + purse0
      await withdraw('alice', w, dbl, 2)
      await deposit('alice', w, dbl, 1)
      await sleep(delay)
      bots.alice.quit()
      await waitFor(async () => bots.alice.gone, 8000)
      await sleep(150)
      await connect('alice')
      await sleep(2500)
      const purse1 = await balanceSettles('alice', 'doubloon', purse0 - 1)
      await sleep(1500) // past the 1 s delayed save, which must not touch the new session's data
      const purse2 = (await balances('alice')).doubloon
      const inv1 = await coinsOf('alice', dbl)
      rounds.push({ delay, before: total0, after: inv1 + purse2, inv0, purse0, inv1, purse1, purse2 })
    }
    const bad = rounds.filter(r => r.after !== r.before || r.purse2 !== r.purse0 - 1)
    return { pass: bad.length === 0, detail: rounds.map(r => `${r.delay}ms: inv ${r.inv0}->${r.inv1}, purse ${r.purse0}->${r.purse2}, total ${r.before}->${r.after}`).join('; '), data: rounds }
  })
  await invariant('quit-inside-sync-window')
}

async function phaseStopOpen () {
  const dbl = id('Doubloon'); const pny = id('Penny')
  const wa = await openWindow('alice', '/coinpurse')
  const ws = await openWindow('sam', '/coinpurse')
  const took = wa ? await withdraw('alice', wa, dbl, 6) : 0
  const put = ws ? await deposit('sam', ws, pny, 3) : 0
  if (wa) { const s = topSlots(wa).find(x => coinId(x) === dbl); if (s) await click(bots.alice, s.slot, 1, 0) }
  await sleep(500)
  state.notes.stopOpen = { took, put, aliceOpen: !!wa, samOpen: !!ws }
  saveState()
  note('lifecycle.stop-open.prepared', `Alice took ${took} Doubloon out (and holds half a stack on the cursor), Sam put ${put} Penny in; both coinpurses left open; sending /stop`)
  await rc('stop')
  await waitFor(async () => Object.values(bots).every(b => b.gone), 60000, 500)
}

// Prepares a hard kill: the server is SIGKILLed while the bots are still connected, so Paper never
// saves their player data.
async function hardKill (label) {
  const pid = Number(fs.readFileSync(path.join(SMOKE_DIR, 'server.pid'), 'utf8').trim())
  note(`lifecycle.${label}.kill`, `SIGKILL to server pid ${pid}`)
  process.kill(pid, 'SIGKILL')
  await waitFor(async () => Object.values(bots).every(b => b.gone), 30000, 300)
}

async function phaseKillDeposit () {
  const dbl = id('Doubloon')
  await check('lifecycle.kill-deposit.prepare', { actor: NAMES.alice, command: '/coinpurse (deposit 7), close, wait for the save' }, async () => {
    const b0 = (await balances('alice')).doubloon
    const w = await openWindow('alice', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse did not open' }
    const moved = await deposit('alice', w, dbl, 7)
    bots.alice.closeWindow(w)
    await sleep(2000)
    const b1 = (await balances('alice')).doubloon
    state.notes.killDeposit = { moved, b0, b1 }
    saveState()
    return { pass: b1 === b0 + moved, detail: `balance ${b0} -> ${b1} (moved ${moved}); now SIGKILL` }
  })
  await hardKill('kill-deposit')
}

async function phaseKillWithdraw () {
  const dbl = id('Doubloon')
  await check('lifecycle.kill-withdraw.prepare', { actor: NAMES.alice, command: '/coinpurse (withdraw 5), close, wait for the save' }, async () => {
    const b0 = (await balances('alice')).doubloon
    const w = await openWindow('alice', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse did not open' }
    const moved = await withdraw('alice', w, dbl, 5)
    bots.alice.closeWindow(w)
    await sleep(2000)
    const b1 = (await balances('alice')).doubloon
    state.notes.killWithdraw = { moved, b0, b1 }
    saveState()
    return { pass: b1 === b0 - moved, detail: `balance ${b0} -> ${b1} (moved ${moved}); now SIGKILL` }
  })
  await hardKill('kill-withdraw')
}

// Coins taken out of a coinpurse that is still OPEN when player data is saved (as an autosave does)
// and the server is then killed. Up to 3.13.0 the balance was only written on close, so the coins
// ended up both in the saved inventory and in the balance. The fix saves an open coinpurse about
// 1 second (20 ticks) after a change, so the wait before `save-all` must stay longer than that delay.
const OPEN_SAVE_SETTLE_MS = 2500
async function phaseKillOpen () {
  const dbl = id('Doubloon')
  await check('lifecycle.kill-open.prepare', { actor: NAMES.alice, command: '/coinpurse (withdraw 5), keep it open, save-all, SIGKILL' }, async () => {
    const b0 = (await balances('alice')).doubloon
    const w = await openWindow('alice', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse did not open' }
    const moved = await withdraw('alice', w, dbl, 5)
    await sleep(OPEN_SAVE_SETTLE_MS)
    await rc('save-all')
    await sleep(2500)
    state.notes.killOpen = { moved, b0 }
    saveState()
    return { pass: moved > 0, detail: `withdrew ${moved} with the coinpurse still open (balance before ${b0}); player data saved; now SIGKILL` }
  })
  await hardKill('kill-open')
}

async function phaseKillStorm () {
  await give('alice', 'gold_nugget', 30)
  await give('sam', 'iron_nugget', 30)
  const dbl = id('Doubloon'); const pny = id('Penny')
  const stop = Date.now() + 9000
  const loop = async (who, cur, curId) => {
    while (Date.now() < stop && !bots[who].gone) {
      fire(who, `/currency mint ${cur} 1`)
      const w = await openWindow(who, '/coinpurse', 3000)
      if (w) {
        try { if (Math.random() < 0.5) await deposit(who, w, curId, 1); else await withdraw(who, w, curId, 1) } catch (e) {}
        bots[who].closeWindow(w)
      }
      await sleep(150)
    }
  }
  note('lifecycle.kill-storm.start', 'Alice and Sam mint and cycle their coinpurses for ~9 s; SIGKILL lands mid-flight')
  const loops = [loop('alice', 'Doubloon', dbl), loop('sam', 'Penny', pny)]
  await sleep(6000 + Math.floor(Math.random() * 2000))
  await hardKill('kill-storm')
  await Promise.race([Promise.all(loops), sleep(5000)])
}

async function phaseVerify () {
  const label = process.argv[3] || 'restart'
  // Currencies loaded and readable after the restart (H2 opened, no corruption).
  await check(`verify.${label}.database`, { actor: NAMES.ben, command: '/currency list all' }, async () => {
    const { matched, lines } = await sayAllPages('ben', '/currency list all', /Doubloon/, 10000)
    return { pass: matched, reply: lines, detail: 'currency list did not show Doubloon after the restart' }
  })
  const expected = {
    'after-stop': 'coins taken out of, or put into, a coinpurse left open at /stop are conserved',
    'after-kill-deposit': `coins put in the coinpurse just before a crash are conserved (moved ${(state.notes.killDeposit || {}).moved})`,
    'after-kill-withdraw': `coins taken out of the coinpurse just before a crash are conserved (moved ${(state.notes.killWithdraw || {}).moved})`,
    'after-kill-open': `coins taken out of a coinpurse still open at a save and a crash are conserved (moved ${(state.notes.killOpen || {}).moved})`,
    'after-kill-storm': 'coins are conserved across a crash in the middle of mints and coinpurse saves'
  }[label]
  if (expected) note(`verify.${label}.expectation`, expected)
  await invariant(label)
}

async function phaseDisband () {
  const pny = id('Penny')
  await check('disband.sam-balance-before', { actor: NAMES.sam, command: '/currency balance' }, async () => {
    const b = await balances('sam')
    state.notes.pennyBefore = b.penny
    saveState()
    return { pass: b.penny > 0, detail: `Sam's Penny balance ${b.penny}` }
  })
  await cmd('disband.owner', 'sam', '/f disband', /Successfully disbanded faction/i)
  await sleep(1500)
  await check('disband.currency-retired', { actor: NAMES.sam, command: '/currency balance; /currency mint Penny 1' }, async () => {
    const { lines } = await say('sam', '/currency balance', /^Penny: /, 6000)
    const tagged = lines.some(l => /^Penny: \d+ \[retired\]$/.test(l))
    await give('sam', 'iron_nugget', 1)
    const m = await say('sam', '/currency mint Penny 1', /no longer active|permission|faction/i, 6000)
    return { pass: tagged && m.matched, reply: [...lines, ...m.lines], detail: `balance line marked [retired]: ${tagged}; mint refused: ${m.matched}` }
  })
  await check('disband.purse-still-works', { actor: NAMES.sam, command: '/coinpurse (withdraw 2, deposit 1)' }, async () => {
    const w = await openWindow('sam', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse did not open after the disband' }
    const shown = purseCount(w, pny)
    await withdraw('sam', w, pny, 2)
    await deposit('sam', w, pny, 1)
    bots.sam.closeWindow(w); await sleep(1500)
    const b = await balanceSettles('sam', 'penny', shown - 1)
    return { pass: shown === state.notes.pennyBefore && b === shown - 1, detail: `purse showed ${shown} (balance was ${state.notes.pennyBefore}); balance now ${b}` }
  })
  await invariant('disband-owner')

  // An operator disbands Alpha (which still has members' balances in Doubloon and Forge).
  await cmd('disband.admin', 'ben', '/f disband Alpha', /Successfully disbanded faction/i)
  await sleep(1500)
  await check('disband.admin-retires', { actor: NAMES.ben, command: '/currency list retired' }, async () => {
    const { lines } = await sayAllPages('ben', '/currency list retired', /Doubloon/)
    return { pass: lines.some(l => /Doubloon/.test(l)) && lines.some(l => /Forge/.test(l)), reply: lines, detail: 'expected Doubloon and Forge in the retired list after an operator disbanded Alpha' }
  })
  await invariant('disband-admin')
}

async function phaseCreative () {
  const dbl = id('Doubloon')
  await rc(`gamemode creative ${NAMES.sam}`)
  await sleep(1000)
  await check('items.creative-copy', { actor: NAMES.sam, command: '(creative) set a hotbar slot to a copy of a Doubloon coin x10', known: 'creative mode lets a player set any item, plugin data included; the coinpurse cannot tell a copy from a minted coin. Expected for trusted creative players; worth a doc note.' }, async () => {
    const Item = require('prismarine-item')(bots.sam.version)
    const ref = bots.alice.inventory.items().find(i => coinId(i) === dbl)
    if (!ref) return { pass: false, detail: 'Alice holds no Doubloon to copy' }
    const copy = new Item(ref.type, 10, ref.metadata, ref.nbt, ref.components ? JSON.parse(JSON.stringify(ref.components)) : undefined)
    if (ref.components) copy.components = JSON.parse(JSON.stringify(ref.components))
    await bots.sam.creative.setInventorySlot(36, copy)
    await sleep(1500)
    const got = await coinsOf('sam', dbl)
    state.notes.forged = got
    saveState()
    return { pass: got === 0, detail: `Sam now holds ${got} Doubloon coins that were never minted` }
  })
  await rc(`gamemode survival ${NAMES.sam}`)
  await sleep(800)
  const forged = state.notes.forged || 0
  await invariant('creative-copy', { expect: { Doubloon: forged }, knownReason: `+${forged} from the creative-mode copy above (by design for creative players)` })
}

const PHASES = {
  'adv-setup': phaseSetup,
  'adv-concurrency': phaseConcurrency,
  'adv-items': phaseItems,
  'adv-uses': phaseUses,
  'adv-members': phaseMembers,
  'adv-disconnect': phaseDisconnect,
  'adv-stop-open': phaseStopOpen,
  'adv-kill-deposit': phaseKillDeposit,
  'adv-kill-withdraw': phaseKillWithdraw,
  'adv-kill-open': phaseKillOpen,
  'adv-kill-storm': phaseKillStorm,
  'adv-verify': phaseVerify,
  'adv-disband': phaseDisband,
  'adv-creative': phaseCreative
}
const LEAVES_SERVER_DOWN = new Set(['adv-stop-open', 'adv-kill-deposit', 'adv-kill-withdraw', 'adv-kill-open', 'adv-kill-storm'])

;(async () => {
  if (!PHASES[PHASE]) throw new Error(`unknown phase ${PHASE}`)
  state = loadState()
  serverLog = new ServerLog(SERVER)
  rcon = new Rcon()
  await rcon.connect()
  for (const key of Object.keys(NAMES)) {
    for (let attempt = 1; ; attempt++) {
      try { await connect(key); break } catch (e) {
        if (attempt >= 4) throw e
        console.log(`    note: ${NAMES[key]} could not join (${e.message}); retrying`)
        await sleep(10000)
      }
    }
    await sleep(1500)
  }
  const label = PHASE === 'adv-verify' ? `${PHASE}.${process.argv[3] || ''}` : PHASE
  const bootLog = fs.readFileSync(serverLog.file, 'utf8')
  // Startup exceptions are recorded once per boot, by the first phase on it.
  if (!state.bootChecked || state.bootChecked !== BOOT) {
    const bootExceptions = exceptionsIn(bootLog)
    record({ id: `${label}.boot`, actor: 'server', command: `boot ${BOOT}`, pass: bootExceptions.length === 0, detail: bootExceptions.length ? 'exceptions logged during startup and join' : undefined, exceptions: bootExceptions })
    state.bootChecked = BOOT
    saveState()
  }
  serverLog.mark()
  await sleep(1000)
  await PHASES[PHASE]()
  if (!LEAVES_SERVER_DOWN.has(PHASE)) {
    await closeWindows()
    for (const bot of Object.values(bots)) if (!bot.gone) bot.quit()
    await sleep(1500)
  }
  rcon.close()
  process.exit(0)
})().catch(e => {
  console.error(`phase ${PHASE} aborted: ${e.stack || e.message}`)
  try { record({ id: `${PHASE}.aborted`, pass: false, detail: e.message }) } catch (_) {}
  process.exit(1)
})

