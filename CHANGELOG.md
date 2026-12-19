# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

## [Unreleased]

## [3.14.0] – 2026-12-18

### Fixed
- Coins are no longer lost or copied when the server is killed between the database write and Minecraft's save of the player file (#332). A coinpurse save and a mint now leave a receipt, which names the player, in the player's own saved data in the same step as the inventory change; the player file is saved, and only then is the database written. At the next join the receipts are set against the database: a coinpurse total the database never saw is written, and a mint whose coins never reached the file is added to the coinpurse instead. A receipt written for another player (a copied player file) is ignored and removed. If the player file cannot be saved (a full disk, detected from the file itself, because the server only logs such a failure), the database is left as it was and the coinpurse stays closed, with a message to the player, until saving works again; if the database cannot be reached at join, the coinpurse likewise stays closed and the check is repeated, quickly and then every 30 seconds, without blocking anything else. Save numbers can no longer fall behind the database's after the clock goes back, and a mint receipt is kept until its mint is settled, so coins cannot be credited twice, not even when the player stays away for more than 30 days after the crash. Adds a database migration (two new tables; older releases ignore them). Still not covered: coins on the ground or in containers (saved with the world), the item cost of a mint, an administrator restoring an older player file, a player file saved by another plugin between a click and its receipt, and two servers sharing one database.
- Coins can no longer be copied, or a deposit lost, after a brief database error while a coinpurse is saved. The coinpurse could be opened again at once and was then filled from the old balance. It now stays closed, and the save is retried every five seconds until it is stored. Nothing is lost if the player leaves first: their next join stores it.
- Coins can no longer be copied by taking them out of an open coinpurse just before a server crash. The stored balance was only updated when the coinpurse closed, while the server's autosave could already have saved the taken coins in the player's inventory, so after a crash the player had both. An open coinpurse is now saved one second after each change (several changes in that second are saved once), followed by the player's data. Saves for the same player are applied in the order they were taken, so an older one can never overwrite a newer one. If such a save fails, the player is told once per open coinpurse. `/currency balance` now adds a note while a coinpurse save is still pending, since the balances it shows may be a moment out of date.
- `/currency create` works again. From 3.5.0 it failed every time with a `NullPointerException` in the server log and nothing said to the player (reported by a player). The faction's per-currency permissions are saved before the currency (#254), but they were built through Medieval Factions' permission parser, which looks the currency up and could not find one not yet saved. The permission names are now built from the currency's ID alone. Nothing was saved by a failed attempt, so no currency was left behind.
- `/currency create`, `/currency mint`, faction creation and the startup permission check no longer fail with `NoSuchMethodError` on Medieval Factions 10.x and 11.x. Currencies is compiled against Medieval Factions 5.5.0 and changed factions, roles and players through their Kotlin `copy` methods, whose signatures changed when Medieval Factions added properties (to factions in 8.0.0, and to roles and players in 11.0.0). Each change now goes through the running version's own `copy`, found at runtime, so every version from 5.8 to 11.2.0 is handled. On 11.x, a new faction no longer logs "Could not pass event FactionCreateEvent", and the default role permissions for creating currencies are set again.
- `/currency mint` hands back the item cost whenever recording the mint fails, including on an unexpected error. Before, an error thrown while the power cost was saved (as on Medieval Factions 11.0.0 and later) left the items taken and no coins given.
- Any other error in `/currency create` or `/currency mint` is now logged and reported to the player instead of leaving only a task exception in the console.
- Two currencies can no longer share a name. The name check in `/currency create` found nothing when two currencies already shared a name, and two creations at once could both pass it. The check now sees every currency, and is made again under a lock as the currency is saved. A name made only of `--rename`/`--no-rename` is refused with the usage message. `/currency mint` with a name several currencies share says so and lists their IDs.

### Added
- At startup, an active currency whose faction holds none of its permissions (which a failed `/currency create` from before 3.5.0 could leave behind) has them set up as `/currency create` would have: denied by default and granted to every role that may create currencies. Only missing permissions are added; no currency, balance or existing permission is changed. Currency names held by more than one currency are logged as a warning and left unchanged.
### Fixed (command and listener hardening)
- `/currency set name` (and `/currency rename`) and `/currency set description` now accept an unquoted multi-word currency name, as `info`, `mint` and `retire` do. Only the first word used to be looked up, so with both `Gold` and `Gold Coin`, `/currency rename Gold Coin Silver Coin` renamed `Gold` to `Coin Silver Coin`. When the leading words could name more than one currency, nothing is changed and the candidates are listed with their ids; a quoted name or an id picks one (#304)
- A currency name shared by several currencies (differing only in case) is now reported as ambiguous by `info`, `retire`, `set name` and `set description`, listing the ids, instead of "There is no currency by that name". The rename clash check also counts every currency already holding the new name, so a name held by two currencies could not be given to a third
- A doubled or trailing space no longer reaches a command as an empty argument. `/currency rename Gold ` (trailing space) used to rename `Gold` to an empty name; it now opens the name prompt. A blank name typed at the prompt is refused
- An unexpected error in `balance`, `info`, `list`, `retire`, `set name`, `set description` or `/coinpurse` is now reported to the player in red and logged as SEVERE with its cause. It used to escape the scheduler task as a bare stack trace, leaving the player with no reply
- The coinpurse no longer opens while another is open, or while the one just closed is still being saved. Opening it in that window filled it from the old balance, so coins just taken out were handed out a second time
- Coinpurses still open when the plugin is disabled are now closed and saved first, before the database connection is closed
- Closing the coinpurse now saves every other currency when one currency's balance fails to load or save, and always clears its pending save. Its contents are copied on the main thread before the async save
- A currency item whose maximum stack size is below 1 no longer hangs the server in an endless loop when the coinpurse opens
- `/currency list` now accepts a quoted multi-word faction name
- The rename and description prompts now keep the currency's id rather than the typed name, and the follow-up `/currency info` is skipped for a player who has left
### Fixed (data layer)
- On MySQL and MariaDB, a save made from an out-of-date copy of a balance or currency was silently dropped while being reported as saved. The version check was folded into one `INSERT ... ON DUPLICATE KEY UPDATE`, and the bundled MariaDB driver counts the rows that statement *found*, not the rows it changed, so the check never failed. This could lose the coins in a closing coinpurse, a mint's addition to the minted total, a rename or a retirement. Saves are now a guarded `UPDATE` followed, only when no row exists, by an `INSERT`, so a stale write is refused on every database. H2 was not affected. No schema change was made
- A mint, rename, description change, retirement or faction disband that touches a currency at the same moment as another change no longer fails with "Failed to save currency", and can no longer undo the other change. Each change is now applied to the latest stored currency, one at a time per currency, and is retried on top of a newer version when the database has one
- Two saves of one currency finishing close together could leave the in-memory copy a version behind the database. After that, every mint, rename or retirement of that currency failed until a restart. The cached copy now never goes back to an older version, and a refused save re-reads the currency from the database
- A rename is now checked against other currencies' names under the same lock as `/currency create`, so a rename and a creation (or two renames) can no longer give two currencies one name. A name taken between the check and the save is reported as taken
- A coinpurse save refused because the stored balance had changed is now written again over the newer version (up to three tries) instead of the coins in the coinpurse being lost. When a save fails anyway, the server log now records the player, the currency and how many coins the coinpurse held, so staff can restore them
- When the plugin is disabled, it now waits up to 10 seconds for coinpurse and mint saves still running before it closes the database connection. Before, a save cut off by the closing pool lost the coins it held. When a mint is recorded but the plugin is disabled before the coins can be handed over, the coins owed are logged
- `/currency mint` now refuses more than 2304 coins (a full inventory of 64-stacks) at once. With no item cost, a huge amount used to spawn that many coins as dropped items. A mint that would take the minted total past 2,147,483,647 is refused and its cost handed back, where the total used to wrap round to a negative number. Minted coins are now handed over in stacks no larger than the item allows
- A database that cannot be reached at startup (wrong `database.url`, credentials or host down) now produces one clear log line saying the plugin was disabled and no data was changed, instead of Bukkit's generic "Error occurred while enabling". A failed migration, or a linkage error from Medieval Factions during startup, now also disables the plugin cleanly with the pool closed. A failed migration no longer leaves the server thread's context classloader pointing at Currencies
- `/currency mint` no longer loses items or coins when the player disconnects during it. The item cost was taken, and the coins given, through the player's inventory on later ticks without checking that the player was still online. After the player left, their data had already been saved, so those changes were lost while the minted total was still raised. A player who leaves before the cost is taken now loses nothing and nothing is recorded. A player who leaves after the mint is recorded gets the coins added to their coinpurse balance, and the coinpurse cannot be opened until they have been. A player who has already rejoined gets the coins in their inventory. If the mint fails after the player has left, the item cost is dropped where they were and logged
- Coinpurses left open when the server stops are now saved. Bukkit does not pass events to a plugin that is disabling, so closing them at shutdown never reached the save: coins put in were lost and coins taken out were duplicated, with nothing logged. Their contents are now read and saved directly before the database connection closes (this shipped in 3.12.0-rc.1)
- Closing the coinpurse now writes the player's data to disk right after the balance is saved. The balance went into the database at once, but the inventory reached disk only at the next autosave or quit, so a crash in between gave back coins just put into the coinpurse. The gap is now the moment between the two writes
- An unknown `database.dialect` (a typo such as `H3`) now stops startup with a message naming the values to use (`H2`, `MARIADB`, `MYSQL`), instead of a bare `IllegalArgumentException` behind "could not be enabled". The dialect is now read ignoring case. An empty `database.url`, or one that does not start with `jdbc:`, is refused the same way before any connection is attempted, and the message gives the default URL
- Retiring a disbanded faction's currencies no longer writes to the database on the main thread when Medieval Factions disbands a faction there (for lack of power); the writes move to an async task. An error retiring one currency is logged and the rest are still retired

### Fixed (compatibility and startup)
- The build now fails when the plugin uses a Medieval Factions class, method, field or constructor that a Medieval Factions release lacks, or has changed. `checkMfLinkage` (run by `./gradlew build`; `scripts/check_mf_linkage.py`) links every reference the shaded jar makes into Medieval Factions and the libraries it shades against release jars, as the JVM would, including Kotlin `$default` and value-class methods and abstract methods of the permission types Currencies implements. It finds the `copy` errors fixed above in the 3.11.0 jar (from Medieval Factions 8.0.0 for factions, and 11.0.0 for roles and players), and finds nothing in this one on any release from 5.5.0 to 11.2.0. By default it checks 5.5.0, 7.0.0, 10.2.0, 11.0.0 and 11.2.0; `-PmfLinkageVersions=all` checks all thirteen and `-PskipMfLinkage` skips it offline
- Currencies now says why when it cannot start with Medieval Factions, and disables cleanly: when Medieval Factions failed its own startup and disabled itself (Currencies used to carry on and fail further in with an error that did not say so), when it is older than 5.5.0, or when the plugin named MedievalFactions is not Medieval Factions 5 or later. A release newer than 11.2.x starts with a warning. A `NoSuchMethodError` or other linkage error during startup now names both versions and closes the database pool, where it used to escape the enable as a bare stack trace
- Disabling Medieval Factions while Currencies runs (as PlugMan does when it unloads or reloads Medieval Factions alone) now disables Currencies with a message saying how to get it back, rather than leaving every command working on closed Medieval Factions services
- The faction permission types Currencies registers no longer throw, or answer from a disabled plugin, after Currencies fails to enable part-way or is disabled or reloaded on its own. Medieval Factions cannot unregister them and asks every type about each faction, so such a type now knows no currency. They are registered only once the currency service is ready, and `CREATE_CURRENCY` is not registered a second time on a reload of Currencies alone
- A linkage error (such as `NoSuchMethodError` from an incompatible Medieval Factions) in `balance`, `info`, `list`, `retire`, `set name`, `set description` or `/coinpurse` is now reported to the player and logged with both versions, like any other error, instead of escaping the task
- Faction creation no longer surfaces "Could not pass event FactionCreateEvent" when adding the Currencies permissions fails (for example on a Medieval Factions release whose data classes changed shape). The failure is logged with the Medieval Factions version, the faction is created without them, and the startup permission check adds them on the next start
- Unusable `config.yml` values are reported at startup with the default used instead. A `coinpurse.slots` that is not a multiple of 9 from 9 to 54 made every attempt to open the coinpurse fail; 54 is now used. A negative, `.nan` or `.inf` `currencies.powerCost` gave power to the player minting or wrote `NaN` into their Medieval Factions power; 1 is now used. A boolean in quotes (`'false'`), which Bukkit silently reads as the default, is named in the log
- The unused PlaceholderAPI dependency, and the PlaceholderAPI, jitpack, mikeprimm and rpkit repositories that nothing was resolved from, are gone, and every remaining repository is limited to the groups it serves, so an outage of one repository no longer fails artifacts it never hosted (#270)

### Fixed (coin integrity)
- Coins are now recognised by the currency ID stored on them when the currency was created, together with the item type, rather than by matching every detail of the item. A coin still counts after the currency is renamed, after a player renames it or it takes damage, and after a Minecraft upgrade changes how its item data is stored; before, any such change made the coinpurse drop it as a non-coin on closing and let it past every guard below. An item given the coin's name (and lore) but without the stored ID is still not a coin. Currencies whose item carries no ID are matched as before
- Renaming a currency now renames its coins when their display name was the currency's old name, keeping its colour: the stored coin item, so newly minted coins and coins taken from the coinpurse carry the new name, coins held by players online at once, and other coins when their holder next joins or opens a container. A coin item with a name of its own is left alone (#182)
- Only coins can be put into the coinpurse. Any other item clicked, shift-clicked, dragged or swapped in from the hotbar or off hand used to be accepted and then dropped at the player's feet, wherever the player was, when the coinpurse closed
- A creative player's middle click can no longer copy a stack of coins. The copy could be put in the coinpurse and counted as balance
- Coins can no longer be put into, or fed by a hopper into, a smithing table, stonecutter, loom, cartography table, grindstone, enchanting table, brewing stand, beacon, villager trade or composter (new `currencies.disallowWorkstations`, on by default). A cartography table copies a map coin; the others turn coins into other items or use them up, while the currency's minted total still counted them. The crafter (1.21), which crafts without the crafting event, is now covered by `disallowCrafting`
- Coins can no longer be eaten or drunk, thrown, fired or placed by a dispenser, fed to or used on a mob, or clicked onto a block that takes the item, such as a composter, campfire, flower pot, cauldron or respawn anchor (new `currencies.disallowItemUse`, on by default). Trading, armour stands, allays, doors and chests are unaffected, and droppers still drop coins whole
- A faction's currencies are no longer retired when another plugin cancels the faction's disband. Medieval Factions fires the disband event before the faction is deleted; the currencies are now retired only at the last listener priority, once the disband has not been cancelled. Disbanding still deletes no currency or balance

## [3.11.0] – 2026-11-20

### Fixed
- Usage reporting stayed on when the opt-out was written in a way the plugin did not recognise: under another spelling of the block (`usage_reporting:`, `usageReporting:`), as `usage-reporting: false`, or with another spelling of the switch (`enable: false`, `disabled: true`). When the plugin wrote `config.yml` (on a version change, for example), it also added the bundled `usage-reporting` block, `enabled: true`, next to the operator's setting. Each of these now counts as off, and every save writes `usage-reporting.enabled: false` into the real block, so the file shows that reporting is off.
- Usage reporting now stays off once an operator turns it off. A quoted `enabled: "false"` (or any value that is not a boolean) was read as on. A `config.yml` with a YAML error, which Bukkit loads as empty, was overwritten with the bundled defaults (`enabled: true`) by the save every startup makes, replacing the operator's whole file. Now only `true`, `on`, `yes` or `1` turns reporting on, an opt-out in `config.yml` on disk always wins, every save of `config.yml` keeps it, and a `config.yml` that cannot be parsed is never overwritten (an error is logged and reporting is off).
- An empty `usage-reporting.enabled:` (no value) now turns usage reporting off. Bukkit drops a key with no value, so the bundled `true` used to win.
- The vendored trace client is now 0.8.0, whose opt-outs fail closed: a quoted `"false"` or a typo in `plugins/trace/config.yml`, an unreadable `plugins/trace/config.yml`, and `TRACE_USAGE_REPORTING` set to anything but blank or `true`/`on`/`yes`/`1` (such as `disabled`) now turn reporting off. Details: https://github.com/Stephenson-Software/trace-client-java/pull/51.

## [3.10.0] – 2026-11-18

### Changed
- `COMMANDS.md` now says that `/currencies` is an alias of `/currency`, as declared in `plugin.yml`, so every currency command can be run under either name. The alias was previously undocumented, while the coinpurse aliases `/purse` and `/wallet` were listed
- `USER_GUIDE.md` and `COMMANDS.md` now say that `/currency balance` reports only the coins stored in the coinpurse, that minted coins arrive in the inventory rather than the coinpurse, that closing the coinpurse is what saves the balance, and that renaming a currency does not change the coin item's display name. They previously told players to open the coinpurse to see newly minted coins, and described `/currency balance` as every coin held
- The usage messages of `/currency create` and `/currency retire` now list their optional arguments: `--rename|--no-rename` for `create`, which skips the display-name prompt, and `confirm` for `retire`, which retires the currency without the confirmation prompt. Both were accepted but not shown (#299)
- `CONTRIBUTING.md` now says that chat messages and usage strings are written inline in the Kotlin command and listener classes, and that `plugin.yml` holds the command and permission descriptions. It previously told contributors to change user-facing strings in resource files such as `plugin.yml` or `config.yml`, which hold none of the plugin's messages
- `COMMANDS.md` now says how a currency name containing spaces is given to `/currency mint`, `/currency set name`, `/currency rename` and `/currency set description`. `mint` accepts it as-is or in double quotes, with a trailing number read as the amount. The other three take only the first argument as the currency, so the name must be quoted; unquoted, the first word alone is looked up. This was previously documented only for `/currency info` and `/currency retire`
- The `/currency` description in `plugin.yml`, shown by the server's `/help currency`, now lists all eight subcommands with their arguments. It previously listed only `balance` and `create`, and showed `create`'s required name as optional (#204)

### Fixed
- `/currency create` now strips the double quotes from a quoted multi-word name, as the other `/currency` subcommands do. `/currency create "Gold Coin"` previously saved a currency named `"Gold Coin"` with the quotes included, which `/currency info`, `mint`, `retire`, `set name` and `set description` could then not find by name, and `--rename` gave the coin item the quoted name (#307)
- `/currency mint` now gives coins only after the power cost and the currency's minted total have both been saved. Coins were given first, so when either save failed they were kept while the cost or the minted total went unrecorded. An item cost is now taken before the saves and handed back if either fails, and a power cost is refunded if the minted total then fails to save. The currency is also re-read just before its minted total is saved, so a second mint run close to the first is no longer refused as a version conflict after its coins were given (#296).

## [3.9.0] – 2026-11-07

### Added
- Added unit tests for the jOOQ currency repository, run against an in-memory H2 database built from the plugin's own migration script in the MySQL mode and H2 dialect the default `config.yml` uses, with the item column going through real Bukkit object serialization. They cover that a new currency is stored at version 1 whatever version is passed in, that every field reads back as stored, that a missing legacy ID stays absent, that saving with the current version replaces every field and bumps the version, that saving with a stale or future version is rejected with an optimistic-locking failure and leaves the stored currency untouched, that a name held by another currency is refused by the database, and that currencies are listed across factions and looked up by their own ID

## [3.8.0] – 2026-11-05

### Changed
- `README.md`, `CONFIG.md` and the comment in `config.yml` now say that only commands run by a player are reported, and that repeats of a command within a minute are sent as one counted event. Both have been the case since 3.5.0, but the docs still said every use of a command was reported

## [3.7.0] – 2026-11-01

### Added
- Added unit tests for the jOOQ balance repository, run against an in-memory H2 database built from the plugin's own migration script in the MySQL mode and H2 dialect the default `config.yml` uses. They cover that a new balance is stored at version 1 whatever version is passed in, that saving with the current version replaces the balance and bumps the version, that saving with a stale or future version is rejected with an optimistic-locking failure and leaves the stored balance untouched, that balances are keyed by player and currency together, that a player's balances are listed without other players' balances, and that a zero balance is stored rather than treated as absent

## [3.6.0] – 2026-10-31

### Added
- Added unit tests for the faction permissions that gate minting, retiring, renaming and describing a currency, covering that each parses only its own `PREFIX(<currency id>)` name for a currency that exists, with the currency's name in its description and denied by default, that a name with no currency ID, surrounding text or another permission's prefix is not parsed, and that a faction is offered one permission per currency it owns and none for another faction's currencies. Also covered: that all five currency permissions are registered with Medieval Factions at startup and that each per-currency lookup embeds the currency ID in the name

## [3.5.0] – 2026-10-30

### Changed
- The vendored trace client is now 0.7.0, which coalesces repeated events: the first report of an event is sent at once, and identical reports in the next 60 seconds are counted and sent as one event tagged `coalesced` with the count. `startup` is never held back. Details: https://github.com/Stephenson-Software/trace-client-java/releases/tag/0.7.0.
- `USER_GUIDE.md` now gives 1.19.4 as the oldest supported Minecraft version, matching the README and `minecraft-versions.json`. It previously said 1.13 or later, but the plugin is built against the 1.19 Spigot API
- Usage reporting now counts a `command` event only when a player runs the command; console, command-block and plugin-dispatched commands are no longer reported.

### Fixed
- `/currency create` no longer leaves a currency behind without its faction permissions when saving the faction fails. The currency was saved first and the faction's per-currency permissions second, so a failed faction save left the currency holding its name while no role could mint, rename, describe or retire it, and the name could not be reused to try again. The faction's permissions are now saved first, and the currency is only saved once they have been (#254).

## [3.4.0] – 2026-10-28

### Added
- Added unit tests for saving the coinpurse when it is closed, covering that other inventories and non-player closers save nothing, that each currency's balance is the sum of its stacks, that a currency absent from the coinpurse is saved as zero, that an existing balance is updated keeping its version, that non-currency items are dropped at the player's location, and that a failed save is reported to the player while the remaining currencies are still saved
- Added unit tests for the listeners that keep currency items out of crafting, anvils, furnaces and block placement, covering that each guard refuses a currency with its message, lets other items through, does nothing when its `config.yml` switch is off, and (for crafting and anvils) reports once and ignores an inventory with no player viewing it. Two tests characterize current behaviour: a currency on the cursor clicked into an empty furnace slot is not refused, and smokers are not guarded, reported as #262
- Added unit tests for retiring a faction's currencies when the faction is disbanded, covering that every active currency is retired, that an already-retired currency is not saved again, that retiring changes only the status, that only the disbanded faction's currencies are looked up, and that a failed save is logged while the remaining currencies are still retired
- Added unit tests for setting up the create-currency permission on a newly created faction, covering that the faction defaults deny creating currencies and granting that permission while keeping its other defaults, that a role able to change the faction name may create currencies, that a role able to grant (or to grant the granting of) changing the name may grant (or grant the granting of) creating currencies, that a role with none of these keeps its own permissions unchanged, and that each role is judged on its own permissions
- Added unit tests for `/coinpurse`, covering its permission gate, the player-only check, that the coinpurse is opened with the configured `coinpurse.slots`, that each balance is placed as full stacks plus one partial stack sized by the currency item's own maximum stack size, that a zero balance and a balance for a currency that no longer exists place nothing, that coins which do not fit are dropped at the player's location, and that tab completion offers nothing

### Changed
- `USER_GUIDE.md` now states that disbanding a faction retires every currency it owns

### Fixed
- `currencies.disallowSmelting` now keeps currencies out of furnaces by every route. Previously only the item already in the clicked slot was checked, so a currency could still be put into a furnace from the cursor, by a hotbar number key or off-hand swap, by dragging, or by a hopper, and smokers were not guarded at all (#262).
- `/coinpurse` no longer duplicates coins when the coinpurse is too full to hold a balance. Each currency was added as whole stacks and the excess trimmed afterwards from inside the coinpurse, so a rounded-up stack that did not fit was dropped at the player's feet in full. A full coinpurse and a balance of 10 Gold dropped 64 Gold. Coins that do not fit are now dropped at exactly the amount owed (#267).

## [3.3.0] – 2026-10-18

### Added
- Extended the unit tests to `/currency create`, covering its permission gate, the player-only and usage checks, the empty-hand refusal, the display-name prompt and its `--rename`/`--no-rename` choices, the currency ID stamped onto the item, the faction, role and create-currency permission checks, the name-clash refusal, the faction permission save, and both save-failure paths.
- Added unit tests for the currency and balance services, covering the one-time load of currencies into the cache at startup, lookup by ID, by case-insensitive name and by faction or status, that a save writes through to the repository and caches the repository's result, that balance reads are not cached, and that a version conflict is reported as a conflict and any other repository error as a general failure, leaving the cache unchanged. One test characterizes current behaviour: a currency name shared (ignoring case) by two currencies resolves to neither

## [3.2.0] – 2026-10-10

### Added
- Extended the unit tests to `/currency set description`, covering its permission gate, the faction, role and change-description permission checks and the `currencies.force.desc` bypass, currency ID and quoted multi-word name resolution, the save-failure path, the follow-up `/currency info`, the multi-line chat prompt used when the description is omitted (lines joined with spaces until `end`, and `cancel`), and tab completion. Two tests characterize current behaviour: an unquoted multi-word currency name is not resolved, and typing `end` before any line clears the description

### Changed
- The usage-reporting "Details" link (startup notice, `config.yml` and the docs) now points at https://danielstephenson.dev/usage-reporting, a public page; the previous link led to a private repository and returned 404 for everyone. The vendored trace client is now 0.6.1, which carries the same link in the `plugins/trace/config.yml` header it writes. Details: https://github.com/Stephenson-Software/trace-client-java/releases/tag/0.6.1.

## [3.1.0] – 2026-10-06

### Added
- Extended the unit tests to `/currency set name`, covering its permission gate, the faction, role and change-name permission checks and the `currencies.force.rename` bypass, the name-clash refusal, currency ID and quoted multi-word name resolution, the save-failure path, the follow-up `/currency info`, the chat prompt used when the new name is omitted (including `cancel`), and tab completion. Two tests characterize current behaviour: an unquoted multi-word currency name is not resolved, and changing only the capitalization of a currency's own name is refused as a clash with itself, reported as #235

### Fixed
- `/currency set name` (and `/currency rename`) can change only the capitalization of a currency's name, e.g. `/currency set name Gold GOLD`. Previously the currency was found as a clash with itself and the rename was refused with "There is already a currency with that name." (#235).

## [3.0.0] – 2026-09-28

### Added
- The plugin now reports usage events — `startup` on enable, `command` on each use of `/currency` or `/coinpurse` — to the author's trace server so it is known which plugins are in use. Events carry the plugin name, the event name, and the plugin version or command name; nothing about players or the server. Reporting runs off the main thread, never delays a tick, drops silently when the server is unreachable, and is turned off with `usage-reporting.enabled: false` in `config.yml`. The default config carries the plugin's key, so reporting is active out of the box unless turned off — including on servers upgraded from a version before the `usage-reporting` block existed, whose `config.yml` is never rewritten by `saveDefaultConfig()`: the plugin reads the bundled defaults for any key the file lacks
- Added the project's first unit tests, covering `/currency` subcommand routing and its usage message. The Medieval Factions jar is now also on the test runtime classpath, which mocking the plugin class requires; it remains `compileOnly` for the shaded jar
- Extended the unit tests to `/currency set` routing and tab completion, and to `/currency balance`, whose report is built on the scheduler's async thread and is now exercised by capturing and running the scheduled task
- Extended the unit tests to `/currency retire`, covering its permission and faction-role gates, the confirmation prompt and its clickable confirm component, multi-word currency name resolution, and the save-failure path. Retiring a currency is one of the two supply-mutating commands, so its behaviour is now locked in against regression
- Extended the unit tests to `/currency list`, covering its permission gate, the `all`, `retired` and faction filters (by faction ID and by multi-word faction name, with and without a trailing page number), the invalid-filter, empty-result and out-of-range page messages, and tab completion
- Extended the unit tests to `/currency mint`, covering its permission and faction-role gates, the retired-currency refusal, default and explicit amounts, currency ID and multi-word (quoted and unquoted) name resolution, overflow coins dropped at the player's feet, the power and item costs, and both save-failure paths. Minting is the other supply-mutating command, so the minted total and the power deducted are now asserted. One test characterizes the current acceptance of a negative amount, reported as #225
- A `Dev Release` workflow, which republishes a rolling `dev` prerelease of `main` on every non-documentation push. This is what Dan's Plugin Manager's experimental channel installs from: `/dpm get currencies --experimental` reads `releases/tags/dev`, so without it there is nothing for that command to download. The prerelease is unreleased, unreviewed code and is marked as such.

### Changed
- Usage reporting is now disclosed on every startup: the plugin logs whether reporting is on (and what is sent, and how to turn it off) or off (and why). Two new ways to turn reporting off: `enabled: false` in `plugins/trace/config.yml` (created on first start, shared by every plugin that reports this way) and the environment variables `TRACE_USAGE_REPORTING=off` or `DO_NOT_TRACK=1`. The vendored trace client is 0.2.0. Nothing about what is sent changed; see the README's Usage reporting section
- The vendored trace client is now 0.3.0. `plugins/trace/config.yml` can now carry a `tags:` block whose entries are added to every usage event reported by the plugins on that server, with an event's own tag winning on a key clash; release test servers write `ci: "true"` there so their boots are left out of real-installation figures. A server without a `tags:` block reports exactly as before. Details: https://github.com/Stephenson-Software/trace-client-java/releases/tag/0.3.0.

### Fixed
- Fixed the `/currency` usage message omitting the `rename` subcommand, which is both routed and tab-completed but was never advertised
- Fixed `/currency retire` and `/currency info` failing to resolve a currency whose name was given in double quotes. Bukkit splits arguments on spaces before the plugin sees them, and neither command stripped the quote characters afterwards, so `/currency retire "Gold Coin" confirm` reported that no such currency existed. Both commands now unquote their arguments, as `/currency mint`, `/currency set name` and `/currency set description` already did
- Fixed `/currency mint`, `/currency retire`, `/currency info`, `/currency set name` and `/currency set description` crashing with "An internal error occurred" when an argument was an empty or unbalanced pair of double quotes (`""` or `"`). The bundled Ponder `unquote` throws on that input; the five commands now fall back to the arguments as typed, so a malformed currency name is reported as unknown instead of crashing. Nothing was ever written before the crash, so no stored data is affected (#213)
- The plugin now closes its database connection pool when it disables, and when enabling fails part-way. Currencies shares `medieval_factions_db` with Medieval Factions and never closed its pool, so on every shutdown a connection of its own was left open; that kept the shared database from being closed cleanly and left H2's exit hook to fail against an unloaded classloader, writing `medieval_factions_db.trace.db` and, over time, corrupting the store (#219). An embedded H2 URL that is not in `AUTO_SERVER` mode is also opened with `DB_CLOSE_ON_EXIT=FALSE` (appended to `database.url` unless the setting is already present) so no such hook is registered at all; H2 refuses that setting together with `AUTO_SERVER=true`, so the default URL is left as configured. The close happens in `onDisable`, while the plugin is still loaded. A failed enable now logs the cause, closes the pool and disables the plugin instead of leaving the pool behind.
- The `Dev Release` workflow now retries publishing the `dev` prerelease before giving up. The release and its tag have to be deleted and recreated for the tag to move to the new commit, and a transient API failure inside that window previously left the repository with no `dev` release at all until the workflow was re-run by hand. Each attempt now starts from a clean slate, and an exhausted retry fails loudly.
- `/currency info` no longer fails partway through on Paper (and other servers whose CraftBukkit package is not versioned): it threw `StringIndexOutOfBoundsException` before printing the item and the minted total. Where the item's details cannot be read, the plain item name is shown.
- `/currency mint` rejects a zero or negative amount ("The amount must be at least 1."). Previously `/currency mint Gold -5` credited the minting player power and lowered the currency's minted total (#225).

## [3.0.0-SNAPSHOT-8-8-2026] – 2026-08-08

### Changed
- Currencies is now developed AI-first. Day-to-day feature work, grooming, review and maintenance run through AI agents working directly against this repository, with the maintainers setting direction and approving what lands. The major version bump marks that change in how the project is built — it is not a break in behaviour, configuration or stored data, and existing installations can upgrade in place. Released as `3.0.0-SNAPSHOT-8-8-2026`: the AI-first line has not yet been verified in live operation, and the dated snapshot designation stays until it has.

### Added
- Added attribution for alyphen to the developers table in `README.md`

### Changed
- Documented that `/currency create` uses the item held in the main hand and accepts `--rename`/`--no-rename` to answer its rename prompt up front
- Corrected `/currency list`, which lists every active currency on the server rather than only the caller's faction's, and documented its `all`/`retired`/faction filters and page argument
- Documented that the amount argument of `/currency mint` is optional and defaults to `1`
- Documented the `confirm` argument of `/currency retire` and the confirmation prompt shown without it
- Documented that `/currency set name` and `/currency set description` fall back to a chat prompt when the new value is omitted
- Corrected the description of `currencies.showAmountMinted`, which controls the `Minted:` line in `/currency info` rather than a message shown after minting
- Corrected `currencies.powerCost`, which is a decimal charged per coin minted rather than an integer charged per mint operation
- Corrected the power cost wording throughout, since the cost is deducted from the minting player's power rather than faction power
- Corrected the description of `currencies.itemCostEnabled`, which consumes the currency's own item type per coin rather than a cost configured per currency

### Removed
- Removed Currencies 1 migration code (`legacy` package and the associated startup migration checks), since servers now run exclusively on Currencies 2

### Fixed
- Fixed `/currency create` with `--rename`/`--no-rename` failing with a database constraint error when a currency with that name already existed, because the duplicate-name check compared against the raw arguments (including the flag) instead of the parsed currency name

## [2.1.0]

### Changed
- Updated dependencies

## [2.0.0]

### Added
- Database-backed storage using jOOQ and Flyway
- HikariCP connection pooling
- Support for MariaDB and H2 databases
- PlaceholderAPI integration
- bStats metrics (plugin ID 12810)

### Changed
- Migrated codebase to Kotlin
- Rewrote currency and balance services

## [1.0.0]

### Added
- Initial release
- Faction-based currency creation and minting
- Coinpurse inventory system
- Power cost and item cost for minting
- Protection against crafting, smelting, placement, and anvil usage of currency items
