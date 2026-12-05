# Configuration Guide

All configuration options are found in `plugins/Currencies/config.yml`. The file is generated automatically on first run.

At startup, every `coinpurse` and `currencies` setting with an unusable value (a boolean written in quotes, a number out of range, text where a number belongs) is logged as a warning naming the setting and the default used in its place.

---

## version

**Type:** string
**Default:** *(set automatically)*
**Description:** The plugin version. This value is managed automatically and should not be changed manually.

---

## database.url

**Type:** string
**Default:** `jdbc:h2:./medieval_factions_db;AUTO_SERVER=true;MODE=MYSQL;DATABASE_TO_UPPER=false`
**Description:** The JDBC connection URL for the database. By default an embedded H2 database is used. Change this to a MariaDB/MySQL URL to use an external database.

**Example (MariaDB):**
```yaml
database:
  url: 'jdbc:mariadb://localhost:3306/currencies'
  dialect: 'MARIADB'
  username: 'currencies_user'
  password: 'secret'
```

---

## database.dialect

**Type:** string
**Default:** `H2`
**Description:** The SQL dialect to use. Supported values: `H2`, `MARIADB`.

---

## database.username

**Type:** string
**Default:** `sa`
**Description:** The database username.

---

## database.password

**Type:** string
**Default:** *(empty)*
**Description:** The database password.

---

## coinpurse.slots

**Type:** integer
**Default:** `54`
**Description:** The number of inventory slots in a player's coinpurse. Must be a multiple of 9 from 9 to 54; any other value is logged as a warning at startup and `54` is used instead.

**Example:**
```yaml
coinpurse:
  slots: 27
```

---

## currencies.showAmountMinted

**Type:** boolean
**Default:** `true`
**Description:** When `true`, `/currency info` includes a `Minted:` line showing the total amount of that currency minted so far. When `false`, the line is omitted.

**Example:**
```yaml
currencies:
  showAmountMinted: false
```

---

## currencies.powerCostEnabled

**Type:** boolean
**Default:** `true`
**Description:** When `true`, minting a currency costs the minting player power.

**Example:**
```yaml
currencies:
  powerCostEnabled: false
```

---

## currencies.powerCost

**Type:** decimal
**Default:** `1`
**Description:** The amount of power deducted from the minting player per coin minted, so minting `n` coins costs `n × powerCost`. Decimal values are supported. Only relevant when `powerCostEnabled` is `true`. A negative, non-finite or non-numeric value is logged as a warning at startup and `1` is used instead.

**Example:**
```yaml
currencies:
  powerCost: 0.5
```

---

## currencies.itemCostEnabled

**Type:** boolean
**Default:** `true`
**Description:** When `true`, minting consumes one item of the currency's own item type per coin minted. The item type is whatever was held when the currency was created, so the cost is fixed per currency rather than configured here.

**Example:**
```yaml
currencies:
  itemCostEnabled: false
```

---

## currencies.disallowCrafting

**Type:** boolean
**Default:** `true`
**Description:** When `true`, currency items cannot be used in crafting recipes, and cannot be put into a crafter (Minecraft 1.21) by a player or a hopper.

**Example:**
```yaml
currencies:
  disallowCrafting: false
```

---

## currencies.disallowSmelting

**Type:** boolean
**Default:** `true`
**Description:** When `true`, currency items cannot be put into a furnace, blast furnace or smoker, whether by clicking, shift-clicking, dragging, swapping from the hotbar or off hand, or by a hopper.

**Example:**
```yaml
currencies:
  disallowSmelting: false
```

---

## currencies.disallowPlacement

**Type:** boolean
**Default:** `true`
**Description:** When `true`, currency items cannot be placed as blocks in the world.

**Example:**
```yaml
currencies:
  disallowPlacement: false
```

---

## currencies.disallowAnvilUsage

**Type:** boolean
**Default:** `true`
**Description:** When `true`, currency items cannot be combined or renamed in an anvil.

**Example:**
```yaml
currencies:
  disallowAnvilUsage: false
```

---

## currencies.disallowWorkstations

**Type:** boolean
**Default:** `true`
**Description:** When `true`, currency items cannot be put into a block that would use them up, turn them into another item or copy them: a smithing table, stonecutter, loom, cartography table (which copies maps), grindstone, enchanting table, brewing stand, beacon or a villager's trade window, whether by clicking, shift-clicking, dragging or swapping. Hoppers, hopper minecarts and droppers cannot feed coins into these, or into a composter. The crafter (Minecraft 1.21) is covered by `disallowCrafting`.

**Example:**
```yaml
currencies:
  disallowWorkstations: false
```

---

## currencies.disallowItemUse

**Type:** boolean
**Default:** `true`
**Description:** When `true`, currency items cannot be used up as items: eaten or drunk, thrown, fired or placed by a dispenser, fed to or used on a mob, or clicked onto a block that takes them (a composter, campfire, flower pot, cauldron, respawn anchor, end portal frame, cake, beehive, vault, decorated pot, spawner or sign). Trading with a villager, dressing an armour stand, handing an item to an allay, and opening doors and chests while holding coins all still work. Placing a coin as a block is covered by `disallowPlacement`; a dropper still drops coins as items.

**Example:**
```yaml
currencies:
  disallowItemUse: false
```

---

## usage-reporting.enabled

**Type:** boolean
**Default:** `true`
**Description:** Whether the plugin reports usage events (see [Usage reporting](#usage-reporting) below). Set to `false` to turn it off. Only `true` (or `on`, `yes`, `1`) turns it on; any other value, a quoted `"false"` included, turns it off. The plugin never writes it back on: a save of `config.yml` keeps an `enabled: false` that is on disk, and a `config.yml` that cannot be parsed is never overwritten (reporting stays off until it is fixed). Other spellings of the block or the switch (`usage_reporting:`, `usageReporting:`, `enable: false`, `disabled: true`), or `usage-reporting: false`, also count as off.

**Example:**
```yaml
usage-reporting:
  enabled: false
```

---

## usage-reporting.endpoint

**Type:** string
**Default:** `https://trace.danielstephenson.dev`
**Description:** The trace server events are sent to.

---

## usage-reporting.key

**Type:** string
**Default:** *(the plugin's key)*
**Description:** Identifies this plugin to the trace server so reports are attributed to it. Not a secret: it ships in the default config and can only report as Currencies. Empty means reporting is off regardless of `usage-reporting.enabled`.

---

## Usage reporting

When the plugin is enabled, and each time a player uses one of its commands, a small event is sent to the
author's [trace](https://github.com/Stephenson-Software/trace-client-java) server so it is known which
plugins are actually in use. Commands sent by anything other than a player (the console, a command block,
or another plugin dispatching as the console) are not reported. An event carries the plugin's name, the
event name (`startup` or `command`), the plugin version, and for a command the command name (`currency` or
`coinpurse`), plus a random server ID (the `server-id` line in `plugins/trace/config.yml`, which identifies
no person, account or IP address; deleting the line gets a new one) — nothing about players or the world.
The first use of a command is sent at once; further uses of it in the next minute are sent as one event
carrying how many there were (the `coalesced` tag). Sending
happens off the main thread, never delays a tick, and
is dropped silently if the server cannot be reached. Set `usage-reporting.enabled` to `false` to turn
it off; the plugin says on every startup whether reporting is on, and why not when it is off.

Two further switches win over this file: `enabled: false` in `plugins/trace/config.yml` (created the
first time a plugin that reports this way starts) turns reporting off for every such plugin on the
server, and the environment variables `TRACE_USAGE_REPORTING=off` or `DO_NOT_TRACK=1` turn it off for
the whole process. Details: https://danielstephenson.dev/usage-reporting
