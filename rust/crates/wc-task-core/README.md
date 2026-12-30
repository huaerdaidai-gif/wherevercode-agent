# wc-task-core

Task-dispatch state machine. The transition table mirrors
`contracts/transitions.json` v1 exactly: `transition(kind, from,
action)` returns the next `State`, or `None` when the
(kind, from, action) triple is not a legal row. Illegal transitions
are rejected, never silently coerced.

Public surface: `Kind` (work / review / pack), `State` with
`as_str` / `parse` / `from_str` wire names, `is_terminal`,
`transition`, `Task`, `TransitionError` and `StateParseError`.
Pure types and validation: no IO, no clock, no persistence.

Dependencies: none.

Real-device verification: NOT_RUN. This is the shared state machine
only; end-to-end dispatch on a real device is proven (or not) by the
shells and server that embed it.

License: Apache-2.0
