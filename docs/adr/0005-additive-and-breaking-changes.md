# 0005. Two change APIs: additive and breaking

Status: accepted, 2026-11-23 (revised same day)

## Context
Both agents and humans write definitions. Some changes are safe; others break existing data, existing clients or both. The world above us has decisions to make about breaking changes; our job is to make them explicit.

## Decision
A change is **additive** if it cannot fail and cannot change the meaning of any existing row or any previously valid request. Anything else is **breaking**.

- `PATCH /m/{type}` (a JSON merge patch of the definition, RFC 7396, like every `PATCH`) accepts additive changes only; a breaking diff is refused with a pointer to the breaking endpoint. A new required field with a default is additive: the default is **materialised** onto every existing entity on apply, as a new version attributed to the meta-transaction. Defaults are applied at write time when a field is omitted; changing a default later affects only future writes. Stored data always literally conforms.
- `POST /m/{type}/breaking-changes` accepts breaking changes. It requires a reason and a caller flag, may include a JSONata transformation (0006), is dry-run before confirmation, and reports what will break for both data and clients.
- **Removing a machine state requires a state mapping** in the change, checked up front. A machine change can never leave an entity in a state that no longer exists.
- Additive changes to a named machine apply to every type that attaches it. Breaking changes to a machine attached to more than one type are refused in v0; fork the machine and move each type across instead (0025).
- Entities still invalid after a breaking change go onto a worklist. They must be fixed before any other write or any transition, including to a terminal state. The fix is `POST /e/{type}/{id}/repair`: allowed only on worklist entities, may set any field including machine instances, must produce a valid entity, recorded with actor and reason.
- History is not rewritten; past versions stay valid under the definition in force at their valid time.
- v0 changes touch one entity type at a time.

As built (2026-12-12):
- `POST /m/{type}/breaking-changes` (and `/s/{machine}/…`) takes `{"patch", "transform", "state-mappings", "confirm"}`. Without `confirm` it is a dry run returning counts (`checked`, `migrated`, `non-conforming`), up to five sample failures and a `token`. Sending the same request with `"confirm": token` applies it; a token that no longer matches the definition or the request is refused with 409.
- The definition version is recorded with `circus/op` `break`; the reason travels as provenance.
- The worklist (`GET /e/{type}/non-conforming`) is computed on read by validating current entities against the current definition. Nothing is stored for it.
- `POST /e/{type}/{id}/repair` takes a merge patch that may touch machine instances; it is refused on an entity that already conforms.

## Consequences
- We must classify changes reliably and reject ones sent to the wrong API.
- Breaking changes are searchable, alertable and, later, privileged by path.
- Read-time defaults were rejected: they force null handling into every query, and changing a default would silently change the meaning of existing rows while being filed as additive.
- New states and enum values are additive because clients derive enumerations from the definition (0020).
