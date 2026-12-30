#!/bin/sh

# -ignoreMigrationPatterns='*:missing'
#   Production and UAT history tables record migrations that are not in this repo (collection
#   V20201211131731__added_idx_ddl; billing V20251207120000 from an unmerged branch). With the default
#   setting Flyway refuses to migrate when an applied migration is missing locally.
# -postgresql.transactional.lock=false
#   Several BMC migrations use CREATE INDEX CONCURRENTLY so live tables are not write-locked. Flyway's
#   default lock is held inside a transaction, which makes CONCURRENTLY wait forever.
flyway -url=$DB_URL -table=$SCHEMA_TABLE -user=$FLYWAY_USER -password=$FLYWAY_PASSWORD -locations=$FLYWAY_LOCATIONS -baselineOnMigrate=true -outOfOrder=true -ignoreMigrationPatterns='*:missing' -postgresql.transactional.lock=false migrate
