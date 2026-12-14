# Hand legacy naming migration

New installs use neutral names only:

- launchd label `com.wherevercode.hand`, systemd unit `wherevercode-hand.service`
- env `WHEREVERCODE_HAND_STATE_DIR`, build env `WHEREVERCODE_PLATFORM_CHANNEL`
  (BuildConfig field `PLATFORM_CHANNEL`)
- install success marker `WHEREVERCODE_HAND_INSTALLED`

Compatibility kept deliberately (do not delete without a migration plan):

- Upgrade (install) disables legacy user units
  `wherevercode-v5-hand.service` / `v5-hand.service`, deletes their unit
  files and runs `daemon-reload` before enabling the new
  `wherevercode-hand.service` (verified active), and removes the legacy
  `com.wherevercode.v5-hand.plist` after bootout, so no legacy service
  can restart at next login alongside the new one.
- Uninstall enumerates new and legacy plists/units independently (both
  are stopped, confirmed stopped and deleted even when they coexist),
  disables and deletes all three unit names, then `daemon-reload`.
- Self-update rollback watchdog restarts the new
  `wherevercode-hand.service` user unit first, falling back to legacy
  units only on not-yet-migrated installs, instead of nohup.
- `WHEREVERCODE_PLATFORM_V5_CHANNEL` is read as a fallback when the new
  env name is unset.
- Production domain, database filename and token prefix are deployment
  identifiers, not product naming; renaming them needs its own migration.
