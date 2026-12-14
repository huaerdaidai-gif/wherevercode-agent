# Hand legacy naming migration

New installs use neutral names only:

- launchd label `com.wherevercode.hand`, systemd unit `wherevercode-hand.service`
- env `WHEREVERCODE_HAND_STATE_DIR`, build env `WHEREVERCODE_PLATFORM_CHANNEL`
  (BuildConfig field `PLATFORM_CHANNEL`)
- install success marker `WHEREVERCODE_HAND_INSTALLED`

Compatibility kept deliberately (do not delete without a migration plan):

- Install/uninstall/self-update still stop, restart and remove legacy
  `com.wherevercode.v5-hand`, `wherevercode-v5-hand.service` and
  `v5-hand.service`, so old installs upgrade, stop and uninstall cleanly.
- `WHEREVERCODE_PLATFORM_V5_CHANNEL` is read as a fallback when the new
  env name is unset.
- Production domain, database filename and token prefix are deployment
  identifiers, not product naming; renaming them needs its own migration.
