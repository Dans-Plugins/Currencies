package com.dansplugins.currencies.persistence

import org.flywaydb.core.Flyway

/**
 * Brings the database up to this release's schema.
 *
 * MySQL and MariaDB cannot roll back DDL, so a migration that failed part way leaves a failed row in
 * the history that makes every later start refuse with "contains a failed migration". Every
 * statement of this plugin's scripts is safe to run again, so such a row is cleared first. The
 * record of a newer release's migration is left alone.
 */
internal fun migrateDatabase(flyway: Flyway) {
    flyway.repair()
    flyway.migrate()
}
