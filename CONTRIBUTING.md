# Contributing

## Thank You

Thank you for your interest in contributing to Currencies! This guide will help you get started.

## Links

- [Website](https://dansplugins.com)
- [Discord](https://discord.gg/xXtuAQ2)

## Requirements

- A GitHub account
- Git installed on your local machine
- A Java IDE or text editor
- A basic understanding of Kotlin

## Getting Started

1. [Sign up for GitHub](https://github.com/signup) if you don't have an account.
2. Fork the repository by clicking **Fork** at the top right of the repo page.
3. Clone your fork: `git clone https://github.com/<your-username>/Currencies.git`
4. Open the project in your IDE.
5. Build the plugin: `./gradlew build`
   If you encounter errors, please open an issue.

## Identifying What to Work On

### Issues

Work items are tracked as [GitHub issues](https://github.com/Dans-Plugins/Currencies/issues).

### Milestones

Issues are grouped into [milestones](https://github.com/Dans-Plugins/Currencies/milestones) representing upcoming releases.

## Making Changes

1. Make sure an issue exists for the work. If not, create one.
2. Switch to `main` and update it: `git checkout main && git pull`
3. Create a branch: `git checkout -b <branch-name>`
4. Make your changes.
5. Test your changes.
6. Commit: `git commit -m "Description of changes"`
7. Push: `git push origin <branch-name>`
8. Open a pull request against `main`, link the related issue with `#<number>`.
9. Address review feedback.

### User-Facing Messages

Currencies has no language files. Chat messages and usage strings are written inline in the command and listener classes under `src/main/kotlin/`, so change a message where it is sent. If `COMMANDS.md` or `USER_GUIDE.md` describes the message or the behaviour around it, update that page in the same pull request.

`src/main/resources/plugin.yml` holds the command descriptions shown by the server's `/help` and the permission node declarations. A permission added or changed there also needs its row in the permissions table in `USER_GUIDE.md`. If you add a localization or language file structure, document it in your pull request.

## Testing

Run the unit tests with:

Linux: `./gradlew clean test`
Windows: `.\gradlew.bat clean test`

`./gradlew build` (and `./gradlew check`) also runs `checkMfLinkage`, which needs Python 3 and links every class, method and field the plugin uses from Medieval Factions against Medieval Factions release jars (downloaded once into the Gradle user home). Currencies compiles against the Medieval Factions 5.5.0 API, so a member whose signature changed in a later release compiles and passes the unit tests, then fails on a live server with `NoSuchMethodError`; this check fails the build instead. `-PmfLinkageVersions=all` checks every release from 5.5.0 to 11.2.0, and `-PskipMfLinkage` skips the check when building offline. A new Medieval Factions release is added to `mfLinkageJars` in `build.gradle` with its SHA-256, and to `NEWEST_TESTED` in `MedievalFactionsCompatibility`.

For manual testing, start a local Spigot server using the helper script:

    ./up.sh

To stop the local Spigot server when you're done testing:

    ./down.sh

### Live smoke test

Unit tests mock Medieval Factions, so they cannot catch a command that breaks only against the real
plugin. `scripts/smoke/run.sh` boots a throwaway Paper server (1.21.11 by default) with Medieval
Factions (11.2.0 by default) and the Currencies jar, has four bot players (mineflayer, offline mode)
and the console run every `/currency` subcommand and `/coinpurse`, restarts the server twice to check
that currencies, balances, descriptions and retirement persist, and records every exception the
server logs against the step that caused it.

    scripts/smoke/run.sh                 # builds the shadow jar, then tests it
    scripts/smoke/run.sh --jar path.jar  # tests a given jar, e.g. another branch's build

Needs Java 21+, Node.js 18+ and network access for the first run (Paper, Medieval Factions and
mineflayer are downloaded and cached under `~/.cache/currencies-smoke` and `scripts/smoke/node_modules`).
The server listens on 127.0.0.1:25631 with RCON on 25632 (`SMOKE_PORT`, `SMOKE_RCON_PORT`); other
versions are set with `MC_VERSION` and `MF_VERSION`. A run takes ten to fifteen minutes.

The report is written to `build/smoke/report.md` and the exit status is non-zero when any check
fails or any exception is logged (rows marked `KNOWN` are recorded but do not fail the run). If
`/currency create` itself fails, the currencies the later checks need are created with an older
release (`SEED_VERSION`, default 3.4.0, which saves the currency before the faction) and the jar under
test is swapped back in, so the rest of the commands are still exercised; `--seed never` turns that
off. `SMOKE_POWER_COST=false` turns `currencies.powerCostEnabled` off for every boot, which lets the
coin, coinpurse and balance checks run when the power deduction in `/currency mint` is broken.

`--suite adversarial` runs a different scenario set (`scripts/smoke/adversarial.js`) that hunts for
the ways a real server loses or duplicates coins: same-name creates and renames sent in the same
tick, mint spam, the coinpurse opened while minting and renaming, counterfeits (a nugget named like
the coin, by `/give` and by a real anvil), the crafting table, the crafter block, a hopper into a
furnace, placing a coin block, number-key and offhand swaps into the coinpurse, kicking or losing a
member who holds a balance, disbanding a faction whose currency has balances, disconnecting with the
coinpurse open, quitting straight after `/currency mint`, `/stop` with coinpurses open, and SIGKILL
right after coins go into or out of the coinpurse (also one kept open across a save) and in the
middle of mints. After every scenario it checks that coins are conserved: coins in inventories + on the ground + coinpurse balances must
equal each currency's minted total, and the report has a table of every check. It runs with the power
cost off (`SMOKE_POWER_COST=true` turns it back on) and takes about 25 minutes.

    scripts/smoke/run.sh --suite adversarial --jar path.jar
    MC_VERSION=1.19.4 scripts/smoke/run.sh --suite adversarial --jar path.jar   # the crafter step is skipped

Test servers start with `TRACE_USAGE_REPORTING=off`, so runs send no usage reports.

## Questions

Ask in the [Discord server](https://discord.gg/xXtuAQ2).
