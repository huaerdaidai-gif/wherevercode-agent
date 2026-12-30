# wc-runtime

Real-IO layer above the pure crates: `wc-protocol` frame streams
over any `Read`/`Write` with corrupt-byte resync, a persistent
`wc-audit` log with backup-slot recovery through `wc-storage`, a
persistent `wc-channel` dedup inbox (`WCD2` records in two
generation-arbitrated slots, legacy `WCD1` migrated on open,
diverged writers fail closed) that survives restart, a
persistent `wc-task-server` dispatch ledger (`WCT1` snapshots in
two generation-arbitrated slots, diverged writers fail closed),
a persistent hand engine (`PersistentHand`: the `wc-hand`
audit log, tail anchor and emergency-stop latch as one
checksummed `WCH1` record in two generation-arbitrated
slots; every audit append is durable before the operation
proceeds, so `hand_allowed` lands before the executor runs
and a restart keeps the stop latched and executed commands
denied; diverged/corrupt slots fail closed, a partial write
poisons the instance until reopen while emergency stop
still latches), the frozen `WCM1` mention byte layout pinned by golden
vectors, and channel signaling over the wire: a mention plus
its per-channel sequence position in one `Signal` protocol
frame (`encode_mention_frame` / `decode_mention_frame`), so a
receiver orders it with `SequenceTracker` and dedups it
through `ChannelInbox` — replay and re-delivery fail closed,
and a persistent gateway (`PersistentGateway`: config
switches, validated user rules and the subscription group
with health / round-robin cursor / last-selected as one
checksummed `WCG1` record in two generation-arbitrated
slots; every mutation is durable before it is visible, so a
restart keeps user `Reject` rules and circuit-broken nodes;
diverged/corrupt slots fail closed, a partial write poisons
the instance — deciding included — until reopen). No
subscription fetching, node probing or traffic forwarding
happens here; that stays shell work and is NOT_RUN.

No clock, no chosen network address, no new dependency. Callers
supply timestamps and already-connected streams. Real-device
verification NOT_RUN.
