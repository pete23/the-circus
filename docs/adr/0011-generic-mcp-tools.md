# 0011. Generic MCP tools with per-type schemas

Status: accepted, 2026-11-23

## Context
One MCP tool per type and operation gives the best typing, but the tool count grows with the model and fills agents' context.

## Decision
Expose a fixed set of generic tools that take an entity type. Publish each type's generated schema as an MCP resource.

As built (2026-12-12): `POST /mcp` speaks JSON-RPC 2.0 (MCP's HTTP transport, answered as JSON; no server-initiated stream). Fifteen tools: `list_types`, `describe_type`, `describe_machine`, `query`, `get`, `create`, `update`, `transition`, `repair`, `batch`, `history`, `changes`, `propose_change`, `breaking_change`, `non_conforming`. Types and machines are defined with `create` on `entity` and `machine`, as over HTTP. Resources: `circus://types/{name}`, `circus://machines/{name}`, and the skill `circus://skills/modelling`, which `initialize` points to. A refused write is a tool result with `isError`, carrying the same problem as the HTTP API. Actor defaults to `mcp`.

## Consequences
- Tool count is constant.
- Agents must read a type's schema before writing to it; tool descriptions should say so.
