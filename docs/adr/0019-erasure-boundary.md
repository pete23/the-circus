# 0019. Erasure: sensitive attributes live in a vault

Status: accepted, 2026-11-23. Revised 2026-12-12: XTDB's `ERASE` removes a whole document, every version of it, so it cannot remove only some attributes.

## Context
Attributes marked sensitive must be erasable for one entity while the rest of its history stays. XTDB `ERASE` works on whole documents. The options were: erase the whole entity (its history goes, references dangle); erase and rewrite history without the sensitive fields (new system times, provenance links break, and it rewrites history); or keep sensitive attributes in a document of their own.

## Decision
- Each type with sensitive attributes has a second table, its **vault**, keyed by entity ID. Every write splits the row: sensitive attributes (top-level, and machine attributes as `field/attr`) go to the vault, the rest to the main table, in the same transaction at the same valid time. Reads join them by ID, and versions by valid-from as well.
- `POST /e/{type}/{id}/erase`, with a reason, runs `ERASE` on the vault record only, and writes one main version with `circus/op` `erase` and `circus/erased` true. Erasure is therefore itself a change in the history feed.
- An erased entity is read-only: its required sensitive attributes are gone. It is not on the worklist. References to it still resolve.
- Erasure covers what we store. Copies already delivered through the history feed, dry-run samples or exports are the recipient's obligation.

## Consequences
- Every version of the rest of the entity's history is untouched, provenance included. Replaying the feed after erasure simply lacks the erased fields.
- A write to a type with sensitive attributes puts two documents; a read makes two queries. These are different data, not copies (0024).
- Marking an attribute sensitive later moves it to the vault from then on (every entity is rewritten); earlier versions keep the value in the main history, beyond erasure. The classifier says so.
- To verify: XTDB 2.x log retention, since the underlying log holds original transaction payloads. Erasure is only complete if the log's retention is short and the object store holds the lasting copy.
