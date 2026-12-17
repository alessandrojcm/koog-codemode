# Snapshots only speed up replay, and come later

psychoscript can suspend a run and save the VM as bytes, but those bytes only resume on the exact build that wrote them. Durable code mode ships without snapshots. When replay cost justifies them, a snapshot will cover the journal prefix up to some `seq` and be stored in object storage under its build hash. A recovering node uses a snapshot only when its own build hash matches and the journal holds the full prefix the snapshot covers. Otherwise it discards the snapshot and replays from the journal. A snapshot never changes what the journal says.

## Consequences

- Snapshots can only be taken while no sync call, non-idempotent async call or durable `start` is pending, so tool host functions must be marked `idempotent()` or become `DurableFunction`s.
- Treat stored snapshots like code: an edited snapshot controls the resumed run.
- Snapshots also enable programs that wait days for an external event (human approval, for example) without holding a process. That is a separate feature, not part of recovery.
