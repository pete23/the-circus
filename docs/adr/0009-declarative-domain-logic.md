# 0009. Declarative-only domain logic

Status: accepted, 2026-11-23

## Context
Low-code platforms tend to grow a scripting layer, and then become an application server.

## Decision
Inside the-circus, domain logic is declarative only: types, required fields, ranges, lengths, patterns, uniqueness, referential integrity and transition guards as simple predicates, including `any` / `all` / `none` over owned references ("all owned `signature`s are `signed`", "has an owned `offer` in `extended`"). Richer logic lives in the apps built on top, which react to the history feed (0015). The one exception is JSONata transformations (0006).

Guards, as built (2026-12-12): `all`, `any`, `not`, `eq` and `present` over paths into the entity, and `children`, which quantifies (`any` / `all` / `none`, with an optional `where`) over entities of another type whose `owned` reference points at this one. A machine's own guards see only its instance and may not use `children`; an attachment's `guards` see the whole entity. Guards are evaluated on the entity before the transition. A new or changed guard is a breaking change; removing one is additive.

## Consequences
- Definitions stay readable by humans and checkable by us.
- Some rules will have to live above us; that is the intended boundary.
