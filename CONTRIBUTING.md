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

## Questions

Ask in the [Discord server](https://discord.gg/xXtuAQ2).
