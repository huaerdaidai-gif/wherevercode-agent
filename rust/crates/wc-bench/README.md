# wc-bench

Std-only performance benchmarks for the workspace hot paths. No
criterion and no external dependencies: the harness is
`std::time::Instant` + `std::hint::black_box`, so it builds and runs
offline on every platform the workspace targets.

## Run

```sh
cargo run --release -p wc-bench            # full iteration counts
cargo run --release -p wc-bench -- --quick # 1/10 iterations (smoke)
```

Always use `--release`; the header line prints the profile so a debug
table cannot be mistaken for a release result. Each benchmark warms up
(`iters / 100` operations), times one run, and prints `ns/op`,
`ops/sec`, and a checksum folded from the outputs (so the work cannot
be optimised away and output changes are visible).

Covered hot paths: protocol CRC32 and frame encode/decode, audit
append and whole-chain verify, task-core transition, memory-store
put+get, channel dedup offer (fresh and duplicate), and gateway
`decide` against 100 user rules.

## Reading the numbers

One timed run after warmup is a regression signal, not a publishable
micro-benchmark. Compare `ns/op` before/after a change on the same
machine, ideally idle; do not compare absolute numbers across
machines. CI only compiles this crate and runs its smoke tests — it
does not gate on benchmark numbers.

## Recorded baseline (2026-12-29)

Environment: Linux x86_64 shared VM (AMD EPYC 9D25 host,
`available_parallelism=4`, ~8 GiB RAM), rustc 1.100.1
(20ddd0171 2026-11-25), release profile, baseline commit
`19ee996cb8b400b07e88b1de8ef629e153f3577d` plus this crate. The host
was shared with other work: a repeat run minutes earlier differed by
up to ~2x on several rows (e.g. `protocol_crc32_1kib` 82,349 ns/op,
`gateway_decide_100_user_rules` 62,906 ns/op), so treat this table as
an order-of-magnitude record, not a stable baseline.

| benchmark | iters | ns/op | ops/sec | checksum |
|---|---:|---:|---:|---:|
| protocol_crc32_1kib | 50000 | 179466.7 | 5572 | 0x0000c20ae040bac0 |
| protocol_frame_encode_256b | 100000 | 30924.6 | 32337 | 0x000000000209d9c0 |
| protocol_frame_decode_256b | 100000 | 14958.5 | 66852 | 0x0000000000124f80 |
| audit_append | 50000 | 4259.8 | 234752 | 0xd53eaf29ec4e6e6f |
| audit_verify_1000_entries | 1000 | 2378894.1 | 420 | 0x9d71b1fa84e66410 |
| task_transition | 1000000 | 24.8 | 40253249 | 0x00000000005e188c |
| storage_memory_put_get_256b | 100000 | 4046.7 | 247116 | 0x000000000186a000 |
| channel_dedup_offer_fresh | 100000 | 3369.5 | 296780 | 0x000006a0000186a0 |
| channel_dedup_offer_duplicate | 200000 | 461.5 | 2166621 | 0x0000000000030d40 |
| gateway_decide_100_user_rules | 50000 | 126817.2 | 7885 | 0x000000000010c8e0 |

First observations worth a follow-up look (not fixed here):
`wc-protocol` CRC32 is a table-free bitwise implementation, which
dominates frame encode/decode cost; gateway `decide` with 100 user
rules is the slowest per-call path measured.
