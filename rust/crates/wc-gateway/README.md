# wc-gateway

Outbound gateway rule engine: pure decision logic, no real network IO.
Given a host, a `GatewayConfig` and user rules, `decide` returns a
`Decision` (`RuleAction::Direct` / `Node` / `Reject`) by priority:
user rules (suffix match, later rules override earlier ones), then
built-in ad blocking, built-in foreign domains, built-in domestic
domains, and finally direct as the fallback.

Public surface: `Rule` / `RuleAction` / `RuleSource` / `Decision` /
`GatewayConfig` / `decide` / `UserRuleTable` in the crate root,
`subscription` (subscription node selection and failover) and
`validation` (rule and node config validation).

Dependencies: none.

Persistence and restart recovery live one layer up in
`wc-runtime` (`PersistentGateway`, one `WCG1` two-slot record
for config + user rules + subscription health/cursor);
`SubscriptionGroup::restore` and `HealthState::restore` are
the rehydration entry points it uses.

Real-device verification: NOT_RUN. This crate only decides; wiring it
to a real proxy/TUN on a phone is shell work and is not proven here.

License: Apache-2.0
