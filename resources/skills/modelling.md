# Modelling in the-circus

You are building on a platform that owns the data model. These idioms make the easy
thing the right thing.

## Definitions are entities
- Define a type with `create` on type `entity`, body `{"name": ..., "definition": {...}}`;
  a named state machine with `create` on type `machine`. Retire one with `transition`
  (field `status`, transition `retire`) and a reason.

## Read before you write
- Call `describe_type` (or read `circus://types/{name}`) before creating or changing
  entities of a type. Populate choices (enum values, machine states) from the
  definition, never from memory: definitions change.

## State
- If a field changes over time and the change has a name ("hire", "confirm", "close"),
  it is a state machine, not an enum. Attach one; move it only with `transition`.
- A transition records facts about the process (when, why). If a transition produces a
  business thing (an offer, a contract), that thing is its own entity type, owned by
  the one it belongs to, and a guard checks it ("has an owned offer in extended").
- Reuse named machines (`describe_machine`) before writing a new one. A private inline
  machine is fine for something only one type needs.

## Identity
- We mint every ID. If people will look something up by a natural key (a handle, a
  code), make it a unique attribute and the type's `path-key`.
- References store IDs. Use `owned` when the referring entity belongs to the referred
  one (an offer belongs to its application).

## Changing the model
- Additive changes (new optional attributes, new states, new transitions, defaults)
  go through `propose_change`. Nothing breaks.
- Anything else is breaking. `breaking_change` dry-runs first and tells you exactly
  what will break; send it again with the token to apply it, with a reason. Removing
  a state needs a mapping for the entities in it.
- Entities a breaking change leaves invalid are listed by `non_conforming`; fix them
  with `repair`.

## Several writes that belong together
- Use `batch`: all or nothing, one transaction. Declare `$id` on a create and refer to
  it as `"$name"` later in the same batch.
