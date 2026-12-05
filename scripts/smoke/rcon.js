'use strict'
// usage: node rcon.js "<command>" ["<command>" ...] -- prints each reply
const { Rcon } = require('./lib')

;(async () => {
  const r = new Rcon()
  await r.connect()
  for (const c of process.argv.slice(2)) console.log(`> ${c}\n${await r.cmd(c)}`)
  r.close()
})().catch(e => { console.error(`RCON error: ${e.message}`); process.exit(1) })
