'use strict'
// Live-server smoke scenario for Currencies. Run by run.sh, one phase per server boot:
//
//   create    factions, then every /currency create path (the 3.11.0 NPE lives here)
//   seed      only when create failed: creates the currency with an older Currencies release
//   commands  mint, info, list, balance, coinpurse, set description, rename / set name
//   persist   after a restart: everything above survived; then retire
//   final     after another restart: the retirement survived
//
// Players (offline-mode bots):
//   Alice  owner of faction Alpha, creates and mints Doubloon
//   Mia    member of Alpha (default member role)
//   Sam    in no faction
//   Ben    server operator in no faction (currencies.force.*)
//
// Each check appends one JSON line to $SMOKE_RESULTS with the reply the player saw and every
// exception the server logged while the check ran.

const fs = require('fs')
const { Rcon, makeBot, ServerLog, exceptionsIn, stallsIn, sleep } = require('./lib')

const PHASE = process.argv[2]
const RESULTS = process.env.SMOKE_RESULTS
const SERVER = process.env.SMOKE_SERVER
const BOOT = Number(process.env.SMOKE_BOOT || 0)
const CURRENCY = 'Doubloon'
const RENAMED = 'Ducat'
const SECOND = 'Green Mark' // created by the create phase
const SEED_SECOND = 'Marks' // created by the seed phase when create is broken
const NAMES = { alice: 'Alice', mia: 'Mia', sam: 'Sam', ben: 'Ben' }
const INTERNAL_ERROR = /An internal error occurred|An unexpected error occurred/i

let rcon
let serverLog
const bots = {}

function record (r) {
  fs.appendFileSync(RESULTS, JSON.stringify({ phase: PHASE, boot: BOOT, ...r }) + '\n')
  const mark = r.pass ? 'PASS' : 'FAIL'
  console.log(`  ${mark} ${r.id}  ${r.actor || ''} ${r.command || ''}${r.pass ? '' : `\n       ${r.detail || ''}`}${r.exceptions && r.exceptions.length ? `\n       ${r.exceptions.length} exception(s) logged` : ''}`)
}

// Sends a command as a bot and waits for a reply line matching `expect` (or a known failure).
async function say (bot, command, expect, ms = 10000) {
  const wait = (bot.lastChatAt || 0) + 900 - Date.now()
  if (wait > 0) await sleep(wait)
  bot.lastChatAt = Date.now()
  const start = bot.log.length
  bot.chat(command)
  const deadline = Date.now() + ms
  while (Date.now() < deadline) {
    const lines = bot.log.slice(start)
    if (lines.some(l => expect.test(l))) return { matched: true, lines }
    if (lines.some(l => INTERNAL_ERROR.test(l))) return { matched: false, lines }
    await sleep(100)
  }
  return { matched: false, lines: bot.log.slice(start) }
}

// Runs one check: `fn` returns { pass, detail, reply }. Exceptions logged while it ran are
// attached, and any exception fails the check.
async function check (id, meta, fn) {
  serverLog.mark()
  let r
  try {
    r = await fn()
  } catch (e) {
    r = { pass: false, detail: `harness error: ${e.message}` }
  }
  await sleep(600)
  const text = serverLog.take()
  const exceptions = exceptionsIn(text)
  const stalls = stallsIn(text)
  // Seeding is harness set-up on an old release: its exceptions are kept for the record but do
  // not fail anything.
  const counted = meta.exceptionsInformational ? [] : exceptions
  const pass = !!r.pass && counted.length === 0
  const detail = r.pass && counted.length ? `expected reply seen, but the server logged ${counted.length} exception(s)` : r.detail
  record({ id, ...meta, pass, detail, reply: r.reply, exceptions, stalls: stalls || undefined })
  return pass
}

// A check that is a single command with an expected reply.
async function cmd (id, who, command, expect, opts = {}) {
  return check(id, { actor: NAMES[who], command, expect: String(expect) }, async () => {
    const { matched, lines } = await say(bots[who], command, expect, opts.ms)
    return { pass: matched, reply: lines, detail: matched ? undefined : `expected ${expect}, got ${JSON.stringify(lines)}` }
  })
}

// A console command. Async Currencies commands reply after the RCON response has been sent, so
// the reply is looked for in both the RCON response and the server log.
async function consoleCmd (id, command, expect, opts = {}) {
  return check(id, { actor: 'console', command, expect: String(expect), known: opts.known }, async () => {
    const reply = await rcon.cmd(command)
    const deadline = Date.now() + 5000
    let logged = ''
    while (Date.now() < deadline) {
      logged = fs.readFileSync(serverLog.file, 'utf8').slice(serverLog.offset)
      if (expect.test(reply) || expect.test(logged)) return { pass: true, reply: [reply] }
      await sleep(200)
    }
    return { pass: false, reply: [reply], detail: `expected ${expect} in RCON reply or log; RCON said ${JSON.stringify(reply)}` }
  })
}

async function give (who, item, count) {
  await rcon.cmd(`give ${NAMES[who]} ${item} ${count}`)
  await sleep(800)
}

async function holdItem (who, name) {
  const bot = bots[who]
  let item
  for (let i = 0; i < 50 && !item; i++) {
    item = bot.inventory.items().find(i => i.name === name)
    if (!item) await sleep(200)
  }
  if (!item) { console.log(`    note: ${NAMES[who]} has no ${name} to hold`); return }
  await bot.equip(item, 'hand')
  await sleep(400)
}

// Number of minted coins (items carrying custom data) and raw gold nuggets a player holds.
function coinCounts (who) {
  let coins = 0
  let raw = 0
  for (const i of bots[who].inventory.items()) {
    if (i.name !== 'gold_nugget') continue
    const tagged = (i.components || []).some(c => c.type === 'custom_data') || !!i.nbt
    if (tagged) coins += i.count
    else raw += i.count
  }
  return { coins, raw }
}

async function infoLines (who, name) {
  const { lines } = await say(bots[who], `/currency info ${name}`, /^Minted: |no currency by that name/i)
  return lines
}

async function currencyExists (name) {
  const lines = await infoLines('ben', name)
  return lines.some(l => l.trim() === `=== ${name} ===`)
}

async function balanceOf (who, name) {
  const { lines } = await say(bots[who], '/currency balance', new RegExp(`^${name}: `))
  const line = lines.find(l => l.startsWith(`${name}: `))
  return { line, lines, value: line ? Number(line.slice(name.length + 2).split(' ')[0]) : null }
}

async function openWindow (who, command) {
  const bot = bots[who]
  const opened = new Promise((resolve) => {
    const t = setTimeout(() => resolve(null), 8000)
    bot.once('windowOpen', (w) => { clearTimeout(t); resolve(w) })
  })
  await say(bot, command, /$^/, 10)
  return opened
}

// ---- phases ------------------------------------------------------------------------------------

async function setupFactions () {
  await rcon.cmd(`op ${NAMES.ben}`)
  for (const who of ['alice', 'mia', 'sam']) await rcon.cmd(`deop ${NAMES[who]}`)
  for (const name of Object.values(NAMES)) await rcon.cmd(`gamemode survival ${name}`)
  await cmd('setup.faction-create', 'alice', '/f create Alpha', /created|already in a faction|already exists/i)
  await cmd('setup.faction-invite', 'alice', `/f invite ${NAMES.mia}`, /invited|already/i)
  await cmd('setup.faction-join', 'mia', '/f join Alpha', /joined|already a member/i)
}

async function phaseCreate () {
  await setupFactions()
  await consoleCmd('create.console', `currency create ${CURRENCY}`, /must be a player/i)
  await rcon.cmd(`clear ${NAMES.alice}`)
  await sleep(500)
  await cmd('create.no-args', 'alice', '/currency create', /^Usage: \/currency create/)
  await cmd('create.empty-hand', 'alice', `/currency create ${CURRENCY}`, /must hold the item/i)

  await give('sam', 'minecraft:gold_nugget', 1)
  await holdItem('sam', 'gold_nugget')
  await cmd('create.no-faction', 'sam', `/currency create ${CURRENCY} --rename`, /must be in a faction/i)

  await give('alice', 'minecraft:gold_nugget', 1)
  await holdItem('alice', 'gold_nugget')
  // Exactly what the player on the live server typed: no flag, so the rename prompt comes first.
  await cmd('create.prompt', 'alice', `/currency create ${CURRENCY}`, /display name does not match/i)
  // The prompt's "Yes" button runs this.
  await cmd('create.rename', 'alice', `/currency create ${CURRENCY} --rename`, /^Currency created\.$/, { ms: 15000 })
  const exists = await currencyExists(CURRENCY)
  await check('create.result.exists', { actor: NAMES.ben, command: `/currency info ${CURRENCY}` }, async () =>
    ({ pass: exists, detail: exists ? undefined : `${CURRENCY} does not exist after /currency create` }))

  await cmd('create.duplicate', 'alice', `/currency create ${CURRENCY} --rename`, /already a currency with that name/i)
  await give('mia', 'minecraft:gold_ingot', 1)
  await holdItem('mia', 'gold_ingot')
  await cmd('create.member-no-permission', 'mia', '/currency create Groat --rename', /does not give you permission to create currencies/i)

  // A second currency from an item with no display name, keeping the item's name (--no-rename),
  // with a quoted multi-word name.
  await rcon.cmd(`clear ${NAMES.alice}`)
  await give('alice', 'minecraft:emerald', 1)
  await holdItem('alice', 'emerald')
  await cmd('create.no-rename-quoted', 'alice', '/currency create "Green Mark" --no-rename', /^Currency created\.$/, { ms: 15000 })
  await rcon.cmd(`clear ${NAMES.alice}`)
}

// Harness set-up, not a test: an old release creates the currencies so the later phases have
// something to work on. A seed passes when the currency exists afterwards, whatever else the old
// release logged (Currencies 3.4.0 saves the currency before the faction, so the currency survives
// a failed faction save).
async function phaseSeed () {
  for (const [name, item, flag] of [[CURRENCY, 'gold_nugget', '--rename'], [SEED_SECOND, 'emerald', '--no-rename']]) {
    await rcon.cmd(`clear ${NAMES.alice}`)
    await give('alice', `minecraft:${item}`, 1)
    await holdItem('alice', item)
    await check(`seed.create.${name}`, { actor: NAMES.alice, command: `/currency create ${name} ${flag}`, exceptionsInformational: true }, async () => {
      const { lines } = await say(bots.alice, `/currency create ${name} ${flag}`, /^Currency created\.$/, 8000)
      const ok = await currencyExists(name)
      return { pass: ok, reply: lines, detail: ok ? undefined : `${name} does not exist after seeding` }
    })
  }
  await rcon.cmd(`clear ${NAMES.alice}`)
}

async function phaseCommands () {
  await check('commands.precondition', { actor: NAMES.ben, command: `/currency info ${CURRENCY}` }, async () => {
    const ok = await currencyExists(CURRENCY)
    return { pass: ok, detail: ok ? undefined : `${CURRENCY} does not exist; every check below that needs it will fail` }
  })
  await cmd('root.usage', 'alice', '/currency', /^Usage: \/currency \[/)
  await cmd('root.alias', 'alice', '/currencies', /^Usage: \/currency \[/)

  // mint
  await consoleCmd('mint.console', `currency mint ${CURRENCY} 1`, /must be a player to mint/i)
  await rcon.cmd(`clear ${NAMES.alice}`)
  await cmd('mint.no-args', 'alice', '/currency mint', /^Usage: \/currency mint/)
  await cmd('mint.zero', 'alice', `/currency mint ${CURRENCY} 0`, /amount must be at least 1/i)
  await cmd('mint.unknown', 'alice', '/currency mint Nope 1', /no currency by that name/i)
  await cmd('mint.no-items', 'alice', `/currency mint ${CURRENCY} 2`, /need at least 2 x gold nugget/i)
  await give('alice', 'minecraft:gold_nugget', 8)
  await holdItem('alice', 'gold_nugget')
  await cmd('mint.ok', 'alice', `/currency mint ${CURRENCY} 2`, new RegExp(`^Minted 2 x ${CURRENCY}\\.$`), { ms: 15000 })
  await sleep(800)
  await check('mint.ok.inventory', { actor: NAMES.alice, command: '(inventory)' }, async () => {
    const c = coinCounts('alice')
    return { pass: c.coins === 2 && c.raw === 6, detail: `expected 2 coins + 6 raw nuggets, holding ${c.coins} coins + ${c.raw} raw`, reply: [JSON.stringify(c)] }
  })
  await give('mia', 'minecraft:gold_nugget', 2)
  await holdItem('mia', 'gold_nugget')
  await cmd('mint.member-no-permission', 'mia', `/currency mint ${CURRENCY} 1`, /does not give you permission to mint/i)
  await give('sam', 'minecraft:gold_nugget', 2)
  await cmd('mint.no-faction', 'sam', `/currency mint ${CURRENCY} 1`, /faction|permission/i)

  // info
  await check('info.owner', { actor: NAMES.alice, command: `/currency info ${CURRENCY}` }, async () => {
    const lines = await infoLines('alice', CURRENCY)
    const ok = lines.includes(`=== ${CURRENCY} ===`) && lines.includes('Faction: Alpha') && lines.includes('Minted: 2') && lines.includes('Change name')
    return { pass: ok, reply: lines, detail: 'expected header, Faction: Alpha, Minted: 2 and the Change name button' }
  })
  await cmd('info.no-args', 'alice', '/currency info', /^Usage: \/currency info/)
  await cmd('info.unknown', 'alice', '/currency info Nope', /no currency by that name/i)
  await consoleCmd('info.console', `currency info ${CURRENCY}`, new RegExp(`=== ${CURRENCY} ===`), { known: 'Async commands reply after the RCON response has been sent, so an RCON client sees nothing (a stdin console does see the reply). Recorded, but does not fail the run.' })

  // list
  await cmd('list.default', 'alice', '/currency list', new RegExp(CURRENCY))
  await cmd('list.all', 'alice', '/currency list all', new RegExp(CURRENCY))
  await cmd('list.faction', 'alice', '/currency list Alpha', new RegExp(CURRENCY))
  await cmd('list.retired-empty', 'alice', '/currency list retired', /no currencies|^(?!.*Doubloon)/i)
  await cmd('list.bad-filter', 'alice', '/currency list nosuchfilter', /Invalid filter/i)
  await cmd('list.bad-page', 'alice', '/currency list all 99', /Invalid page number/i)
  await consoleCmd('list.console', 'currency list all', new RegExp(CURRENCY), { known: 'Async commands reply after the RCON response has been sent, so an RCON client sees nothing (a stdin console does see the reply). Recorded, but does not fail the run.' })

  // balance + coinpurse
  await check('balance.zero', { actor: NAMES.alice, command: '/currency balance' }, async () => {
    const b = await balanceOf('alice', CURRENCY)
    return { pass: b.value === 0, reply: b.lines, detail: `expected "${CURRENCY}: 0"` }
  })
  await consoleCmd('balance.console', 'currency balance', /must be a player/i)
  await check('coinpurse.deposit', { actor: NAMES.alice, command: '/coinpurse (shift-click 2 coins in, close)' }, async () => {
    await rcon.cmd(`clear ${NAMES.alice} minecraft:gold_nugget[!minecraft:custom_data]`)
    await sleep(600)
    const w = await openWindow('alice', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse window did not open' }
    const coin = w.slots.find((s, i) => s && i >= w.inventoryStart && s.name === 'gold_nugget')
    if (!coin) { bots.alice.closeWindow(w); return { pass: false, detail: 'no coin in inventory to deposit' } }
    await bots.alice.clickWindow(coin.slot, 0, 1)
    await sleep(600)
    bots.alice.closeWindow(w)
    await sleep(1500)
    const b = await balanceOf('alice', CURRENCY)
    const c = coinCounts('alice')
    return { pass: b.value === 2 && c.coins === 0, reply: b.lines, detail: `expected balance 2 and no coins left in inventory; balance ${b.value}, coins ${c.coins}` }
  })
  await check('coinpurse.alias-shows-coins', { actor: NAMES.alice, command: '/purse' }, async () => {
    const w = await openWindow('alice', '/purse')
    if (!w) return { pass: false, detail: 'coinpurse window did not open' }
    const n = w.slots.slice(0, w.inventoryStart).filter(Boolean).reduce((a, s) => a + s.count, 0)
    bots.alice.closeWindow(w)
    await sleep(1500)
    return { pass: n === 2, detail: `expected 2 coins in the purse, saw ${n}` }
  })
  await consoleCmd('coinpurse.console', 'coinpurse', /must be a player/i)

  // set description
  await cmd('desc.owner', 'alice', `/currency set description ${CURRENCY} A pirate coin`, /description updated/i)
  await check('desc.owner.visible', { actor: NAMES.alice, command: `/currency info ${CURRENCY}` }, async () => {
    const lines = await infoLines('alice', CURRENCY)
    return { pass: lines.includes('Description: A pirate coin'), reply: lines, detail: 'expected "Description: A pirate coin"' }
  })
  await cmd('desc.member-no-permission', 'mia', `/currency set description ${CURRENCY} Mine now`, /does not give you permission to change the description/i)
  await cmd('desc.stranger-no-permission', 'sam', `/currency set description ${CURRENCY} Mine now`, /permission|faction/i)
  await cmd('desc.force', 'ben', `/currency set description ${CURRENCY} Forced by an op`, /description updated/i)
  await cmd('desc.unknown', 'alice', '/currency set description Nope x', /no currency by that name/i)
  await cmd('set.usage', 'alice', '/currency set', /^Usage: \/currency set/)

  // rename / set name
  await cmd('rename.alias', 'alice', `/currency rename ${CURRENCY} ${RENAMED}`, new RegExp(`changed from ${CURRENCY} to ${RENAMED}`))
  await cmd('rename.set-name', 'alice', `/currency set name ${RENAMED} ${CURRENCY}`, new RegExp(`changed from ${RENAMED} to ${CURRENCY}`))
  await cmd('rename.member-no-permission', 'mia', `/currency rename ${CURRENCY} ${RENAMED}`, /does not give you permission to change the name/i)
  // Renaming onto another currency's name must be refused. Only run when the second currency
  // exists: otherwise the rename would succeed and break every later check.
  const second = (await currencyExists(SECOND)) ? SECOND : ((await currencyExists(SEED_SECOND)) ? SEED_SECOND : null)
  if (second) {
    await cmd('rename.taken', 'alice', `/currency rename ${CURRENCY} "${second}"`, /already a currency with that name/i)
  } else {
    await check('rename.taken', { actor: NAMES.alice, command: '(not run)' }, async () =>
      ({ pass: false, detail: `not run: neither ${SECOND} nor ${SEED_SECOND} exists, so there is no name to collide with` }))
  }
  await cmd('rename.force', 'ben', `/currency rename ${CURRENCY} ${RENAMED}`, new RegExp(`changed from ${CURRENCY} to ${RENAMED}`))
  await cmd('rename.force-back', 'ben', `/currency rename ${RENAMED} ${CURRENCY}`, new RegExp(`changed from ${RENAMED} to ${CURRENCY}`))
  await check('rename.balance-kept', { actor: NAMES.alice, command: '/currency balance' }, async () => {
    const b = await balanceOf('alice', CURRENCY)
    return { pass: b.value === 2, reply: b.lines, detail: `expected "${CURRENCY}: 2" after the renames` }
  })
  // Coins minted before the renames must still be recognised by the coinpurse after them.
  await check('rename.coins-still-recognised', { actor: NAMES.alice, command: '/coinpurse (open, close)' }, async () => {
    const w = await openWindow('alice', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse window did not open' }
    bots.alice.closeWindow(w)
    await sleep(1500)
    const b = await balanceOf('alice', CURRENCY)
    return { pass: b.value === 2, reply: b.lines, detail: `expected balance to stay 2 after opening and closing the purse, got ${b.value}` }
  })
}

async function phasePersist () {
  await check('persist.info', { actor: NAMES.alice, command: `/currency info ${CURRENCY}` }, async () => {
    const lines = await infoLines('alice', CURRENCY)
    const ok = lines.includes(`=== ${CURRENCY} ===`) && lines.includes('Description: Forced by an op') && lines.includes('Minted: 2')
    return { pass: ok, reply: lines, detail: 'expected header, "Description: Forced by an op" and "Minted: 2" after restart' }
  })
  await check('persist.balance', { actor: NAMES.alice, command: '/currency balance' }, async () => {
    const b = await balanceOf('alice', CURRENCY)
    return { pass: b.value === 2, reply: b.lines, detail: `expected "${CURRENCY}: 2" after restart` }
  })
  await check('persist.coinpurse', { actor: NAMES.alice, command: '/coinpurse' }, async () => {
    const w = await openWindow('alice', '/coinpurse')
    if (!w) return { pass: false, detail: 'coinpurse window did not open' }
    const n = w.slots.slice(0, w.inventoryStart).filter(Boolean).reduce((a, s) => a + s.count, 0)
    bots.alice.closeWindow(w)
    await sleep(1500)
    return { pass: n === 2, detail: `expected 2 coins in the purse after restart, saw ${n}` }
  })
  await cmd('persist.list', 'alice', '/currency list Alpha', new RegExp(CURRENCY))
  await rcon.cmd(`clear ${NAMES.alice}`)
  await give('alice', 'minecraft:gold_nugget', 1)
  await holdItem('alice', 'gold_nugget')
  await cmd('persist.mint', 'alice', `/currency mint ${CURRENCY} 1`, new RegExp(`^Minted 1 x ${CURRENCY}\\.$`), { ms: 15000 })
  await cmd('persist.rename-permission', 'alice', `/currency rename ${CURRENCY} ${RENAMED}`, new RegExp(`changed from ${CURRENCY} to ${RENAMED}`))
  await cmd('persist.rename-back', 'alice', `/currency rename ${RENAMED} ${CURRENCY}`, new RegExp(`changed from ${RENAMED} to ${CURRENCY}`))

  // retire
  await consoleCmd('retire.console', `currency retire ${CURRENCY}`, /must be a player to retire/i)
  await cmd('retire.no-args', 'alice', '/currency retire', /^Usage: \/currency retire/)
  await cmd('retire.unknown', 'alice', '/currency retire Nope', /no currency by that name/i)
  await cmd('retire.prompt', 'alice', `/currency retire ${CURRENCY}`, /Are you sure you wish to retire/i)
  await cmd('retire.member-no-permission', 'mia', `/currency retire ${CURRENCY} confirm`, /does not give you permission to retire/i)
  await cmd('retire.confirm', 'alice', `/currency retire ${CURRENCY} confirm`, /^Currency retired\.$/, { ms: 15000 })
  await cmd('retire.mint-blocked', 'alice', `/currency mint ${CURRENCY} 1`, /no longer active/i)
  await cmd('retire.list-retired', 'alice', '/currency list retired', new RegExp(CURRENCY))
  await cmd('retire.balance-tag', 'alice', '/currency balance', new RegExp(`^${CURRENCY}: 2 \\[retired\\]`))
}

async function phaseFinal () {
  await cmd('final.list-retired', 'alice', '/currency list retired', new RegExp(CURRENCY))
  await cmd('final.mint-blocked', 'alice', `/currency mint ${CURRENCY} 1`, /no longer active/i)
  await cmd('final.balance', 'alice', '/currency balance', new RegExp(`^${CURRENCY}: 2 \\[retired\\]`))
  const second = (await currencyExists(SECOND)) ? SECOND : SEED_SECOND
  await cmd('final.second-currency', 'alice', `/currency info "${second}"`, new RegExp(`^=== ${second} ===$`))
}

const PHASES = { create: phaseCreate, seed: phaseSeed, commands: phaseCommands, persist: phasePersist, final: phaseFinal }

;(async () => {
  if (!PHASES[PHASE]) throw new Error(`unknown phase ${PHASE}`)
  serverLog = new ServerLog(SERVER)
  rcon = new Rcon()
  await rcon.connect()
  for (const [key, name] of Object.entries(NAMES)) {
    bots[key] = await makeBot(name)
    await sleep(1500)
  }
  // Startup exceptions (plugin enable, migrations) are recorded against the boot itself.
  const bootLog = fs.readFileSync(serverLog.file, 'utf8')
  const bootExceptions = exceptionsIn(bootLog)
  record({ id: `${PHASE}.boot`, actor: 'server', command: `boot ${BOOT}`, pass: bootExceptions.length === 0, detail: bootExceptions.length ? 'exceptions logged during startup and join' : undefined, exceptions: bootExceptions })
  serverLog.mark()
  await sleep(1000)
  await PHASES[PHASE]()
  for (const bot of Object.values(bots)) bot.quit()
  await sleep(1000)
  rcon.close()
  process.exit(0)
})().catch(e => {
  console.error(`phase ${PHASE} aborted: ${e.stack || e.message}`)
  try { record({ id: `${PHASE}.aborted`, pass: false, detail: e.message }) } catch (_) {}
  process.exit(1)
})
