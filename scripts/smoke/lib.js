'use strict'
// Shared helpers for the live-server smoke test: an RCON client, mineflayer bots that keep every
// chat line they receive, and a reader for the server log that attributes exceptions to the step
// that was running when they were logged.

const fs = require('fs')
const net = require('net')
const path = require('path')

const HOST = '127.0.0.1'
const PORT = Number(process.env.SMOKE_PORT || 25631)
const RCON_PORT = Number(process.env.SMOKE_RCON_PORT || 25632)
const RCON_PASS = process.env.RCON_PASS || ''
const VERSION = process.env.MC_VERSION || '1.21.11'

const sleep = (ms) => new Promise(resolve => setTimeout(resolve, ms))
const plain = (s) => String(s).replace(/§./g, '')

class Rcon {
  constructor () { this.id = 0; this.pending = new Map(); this.buf = Buffer.alloc(0) }

  connect () {
    return new Promise((resolve, reject) => {
      this.sock = net.connect(RCON_PORT, HOST, () => {
        this._send(3, RCON_PASS).then(resolve, reject)
      })
      this.sock.on('error', reject)
      this.sock.on('data', d => this._onData(d))
    })
  }

  _onData (d) {
    this.buf = Buffer.concat([this.buf, d])
    while (this.buf.length >= 4) {
      const len = this.buf.readInt32LE(0)
      if (this.buf.length < 4 + len) break
      const body = this.buf.subarray(4, 4 + len)
      this.buf = this.buf.subarray(4 + len)
      const id = body.readInt32LE(0)
      const text = body.subarray(8, body.length - 2).toString('utf8')
      const p = this.pending.get(id) || (id === -1 ? [...this.pending.values()][0] : undefined)
      if (p) {
        this.pending.delete(id)
        if (id === -1) p.reject(new Error('RCON auth failed'))
        else p.resolve(text)
      }
    }
  }

  _send (type, body) {
    const id = ++this.id
    const payload = Buffer.concat([Buffer.alloc(8), Buffer.from(body, 'utf8'), Buffer.from([0, 0])])
    payload.writeInt32LE(id, 0)
    payload.writeInt32LE(type, 4)
    const len = Buffer.alloc(4)
    len.writeInt32LE(payload.length, 0)
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.sock.write(Buffer.concat([len, payload]))
      setTimeout(() => { if (this.pending.delete(id)) resolve('<timeout>') }, 15000)
    })
  }

  async cmd (c) { return plain(await this._send(2, c)) }
  close () { if (this.sock) this.sock.destroy() }
}

function makeBot (username) {
  const mineflayer = require('mineflayer')
  return new Promise((resolve, reject) => {
    const bot = mineflayer.createBot({
      host: HOST, port: PORT, username, version: VERSION, auth: 'offline', checkTimeoutInterval: 120000
    })
    bot.log = []
    // Action-bar text (Medieval Factions' territory titles) is not chat; leave it out.
    bot.on('messagestr', (text, position) => { if (position !== 'game_info') bot.log.push(plain(text)) })
    bot.once('error', reject)
    bot.once('kicked', r => reject(new Error(`${username} kicked: ${JSON.stringify(r)}`)))
    bot.once('spawn', () => resolve(bot))
  })
}

// Reads the server's logs/latest.log from a byte offset, so each step can collect the exceptions
// logged while it ran.
class ServerLog {
  constructor (serverDir) {
    this.file = path.join(serverDir, 'logs', 'latest.log')
    this.offset = this.size()
  }

  size () { try { return fs.statSync(this.file).size } catch (e) { return 0 } }

  mark () { this.offset = this.size() }

  // New log text since the last mark, advancing the mark.
  take () {
    const end = this.size()
    if (end <= this.offset) return ''
    const fd = fs.openSync(this.file, 'r')
    const buf = Buffer.alloc(end - this.offset)
    fs.readSync(fd, buf, 0, buf.length, this.offset)
    fs.closeSync(fd)
    this.offset = end
    return buf.toString('utf8')
  }
}

// Groups exception reports (a WARN/ERROR line naming an exception or error, plus its stack trace
// and "Caused by" lines) out of a chunk of log text.
function exceptionsIn (text) {
  const lines = text.split(/\r?\n/)
  const found = []
  let cur = null
  const head = /(Exception|Error|Throwable)\b|SEVERE|ERROR\]|Could not pass event|Unhandled exception/
  for (const line of lines) {
    // Paper's watchdog thread dumps are reported by stallsIn(), not as exceptions.
    if (/Paper Watchdog Thread/.test(line)) { if (cur) { found.push(cur.join('\n')); cur = null } continue }
    const isTrace = /^\s+at |^\s*Caused by: |^\s+\.\.\. \d+ more|^\s*Suppressed: /.test(line)
    if (isTrace && cur) { cur.push(line); continue }
    if (cur) { found.push(cur.join('\n')); cur = null }
    if (/(WARN|ERROR)\]/.test(line) && head.test(line)) cur = [line]
    else if (/^[\w.$]+(Exception|Error)(: |$)/.test(line)) cur = [line]
  }
  if (cur) found.push(cur.join('\n'))
  return found
}

// Number of times Paper's watchdog reported the server thread as unresponsive (a slow disk or an
// overloaded machine can cause this; a plugin blocking the main thread can too).
function stallsIn (text) {
  return (text.match(/The server has not responded for \d+ seconds/g) || []).length
}

module.exports = { Rcon, makeBot, ServerLog, exceptionsIn, stallsIn, sleep, plain, HOST, PORT, VERSION }
