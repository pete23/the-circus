# 0015. The history feed, not events

Status: accepted, 2026-11-23. Replaces "Events via SSE and webhooks".

## Context
Apps above us need to know what changed: live UIs, reactive business logic, sync jobs, agents waiting on a condition, clients watching definitions. Every one of them asks the same question, "changes since cursor X, for the types I care about". The XTDB transaction history already records everything that occurs; it is the keystone of the system.

## Decision
- No event subsystem and no event records. Changes are read from the transaction history.
- The history query gains two wider scopes: `GET /e/{type}/history?after={tx}` and `GET /history?after={tx}&type=…`, alongside the per-entity one. The cursor is the transaction ID.
- SSE is `Accept: text/event-stream` on the same URLs; long-poll is `?wait=`. Clients hold their own cursors.
- After a commit the writer signals waiting readers to look again. The signal carries nothing, and the writer never waits on readers.
- Webhooks are deferred. If a consumer must be pushed to, a dispatcher is one more reader of the feed with its own cursor.

As built (2026-12-12):
- Every scope returns the same change records: type, id, tx-id, valid period, op, transition, entity, provenance.
- Type and global feeds page by whole transactions (100 per page). The cursor for the next page is in the `Circus-Next` header, and advances even when filters leave a page empty, so an empty body does not mean "caught up" unless the cursor stopped moving.
- Filters: `type` (global), `op`, `transition` (`field/name`), and `machine` with bare `transition` names, which follows a machine across every type attaching it.
- Long-poll: `?wait=N` (at most 60 seconds). SSE: `Accept: text/event-stream`, each change an event whose `id` is its transaction ID; `Last-Event-ID` resumes. Each stream runs on a virtual thread.
- The writer's signal is a counter bumped after each commit; readers wait on it with a timeout and then query again.
- `history` and `non-conforming` are reserved: they may not be path key values.

## Consequences
- Durability, ordering, replay and restart come from XTDB; there is no second record to drift.
- We hold no subscriber state.
- What cannot be derived by comparing versions (operation kind, transition name) is recorded on the version itself (0024).
