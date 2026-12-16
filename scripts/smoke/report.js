'use strict'
// usage: node report.js <smoke-dir> -- turns results.jsonl into a Markdown report on stdout.
const fs = require('fs')
const path = require('path')

const dir = process.argv[2]
const rows = fs.readFileSync(path.join(dir, 'results.jsonl'), 'utf8').split('\n').filter(Boolean).map(l => JSON.parse(l))
const checks = rows.filter(r => typeof r.pass === 'boolean')
const seeded = rows.some(r => r.id === 'seed.note')
const failed = checks.filter(r => !r.pass && !r.known)
const known = checks.filter(r => !r.pass && r.known)
const withExceptions = checks.filter(r => r.exceptions && r.exceptions.length)
const stalls = checks.reduce((n, r) => n + (r.stalls || 0), 0)
const cell = (s) => String(s == null ? '' : s).replace(/\|/g, '\\|').replace(/\n/g, ' ')

const adversarial = rows.some(r => r.suite === 'adversarial')
const out = []
out.push(adversarial ? '# Currencies live adversarial test' : '# Currencies live smoke test')
out.push('')
out.push(`${checks.length - failed.length - known.length}/${checks.length} checks passed, ${failed.length} failed, ${known.length} known limitation(s); ${withExceptions.length} check(s) logged exceptions.`)
if (stalls) out.push('', `**Note:** Paper's watchdog reported the server thread unresponsive ${stalls} time(s). On a slow disk this is environmental; checks that ran during a stall may have timed out.`)
if (seeded) out.push('', '**Note:** `/currency create` did not produce a currency on the jar under test, so the currency used by the later phases was created with an older Currencies release and the jar under test was swapped back in (see `seed.*`).')
out.push('')
out.push('| Result | Check | Boot | Actor | Command | Detail |')
out.push('|---|---|---|---|---|---|')
for (const r of checks) {
  const ex = (r.exceptions && r.exceptions.length ? ` (${r.exceptions.length} exception(s))` : '') + (r.stalls ? ` (server thread stalled; watchdog fired ${r.stalls} time(s))` : '')
  out.push(`| ${r.pass ? 'PASS' : (r.known ? 'KNOWN' : '**FAIL**')} | ${cell(r.id)} | ${r.boot ?? ''} | ${cell(r.actor)} | ${cell(r.command && '`' + r.command + '`')} | ${cell(r.pass ? '' : (r.detail || '') + ex + (r.known ? ` Known limitation: ${r.known}` : ''))} |`)
}
const invariants = checks.filter(r => /^invariant\./.test(r.id) && Array.isArray(r.data))
if (invariants.length) {
  out.push('', '## Coin conservation', '')
  out.push('After each scenario: coins in inventories + on the ground + coinpurse balances, against the minted total. "Change" is the difference this scenario introduced (0 = conserved).', '')
  out.push('| Check | Boot | Currency | Minted | Inventories | Ground | Coinpurses | Held − minted | Change |')
  out.push('|---|---|---|---|---|---|---|---|---|')
  for (const r of invariants) {
    for (const g of r.data) out.push(`| ${cell(r.id)} | ${r.boot ?? ''} | ${cell(g.currency)} | ${g.minted} | ${g.inventory} | ${g.ground} | ${g.balance} | ${g.delta} | ${g.change === 0 ? '0' : `**${g.change > 0 ? '+' : ''}${g.change}**`} |`)
  }
}
if (withExceptions.length) {
  out.push('', '## Exceptions', '')
  for (const r of withExceptions) {
    out.push(`### ${r.id} (${r.actor || ''} \`${r.command || ''}\`)`, '')
    for (const e of r.exceptions) out.push('```', e.split('\n').slice(0, 40).join('\n'), '```', '')
  }
}
out.push('', `RESULT: ${failed.length === 0 ? 'PASS' : 'FAIL'}`)
console.log(out.join('\n'))
