# 0017. Multi-entity writes through /batch

Status: accepted, 2026-11-23

## Context
The data API is one entity per call. Business operations span types ("accept offer → close opening → reject other applications"), and seeding a graph needs each create's ID before the next. Without atomicity, apps are pushed into writing sagas on day one.

## Decision
`POST /batch` takes an ordered list of create, update and transition operations across any entity types, including `entity` itself (0021), so mutually referencing definitions can be created together. A create may declare a temporary ID that later operations reference. Every operation is validated against the current definitions before anything is submitted; the whole batch is written in one XTDB transaction through the single writer. It cannot half-apply.

There is no cap on the number of operations. A safety limit of 100 MB compressed applies to the payload, to be revisited once we see what XTDB tolerates. Large batches are for authorised callers once privilege exists.

Learned building it (2026-12-12):
- Each operation is checked against the database as the batch has changed it so far, including definitions created earlier in the batch. A definition may also refer to any type the batch creates, wherever it appears: checking strictly in order would make mutually referencing types impossible to create.
- A create declares `"$id": "t"`; later operations write `"$t"` anywhere a UUID is expected.
- An entity may appear at most once in a batch, so each version in the history is exactly one operation (0024). Create-then-transition in one batch is refused.
- A single write is a batch of one: there is one write path.
- The 100 MB limit is on the request body as received; compressed bodies are not handled yet.

## Consequences
- XTDB's multi-table transactions do the heavy lifting.
- A second write shape for generators (OpenAPI, MCP) to support.
- Eventual consistency via the history feed remains available but is not the only option.
