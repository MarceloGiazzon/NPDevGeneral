# ADR-0017 A closed, typed model and one UI renderer

## Status

**ACCEPTED - 2026-12-22**, recording decisions of 2026-06-18 and of the typed-surface work that followed.

## Context

The model language described more than the runtime used, through separate paths for separate features. Features
added as entries in an open `metadata` object were invisible to the coverage gate: several shipped with no model in
the corpus using them, and nothing could notice.

## Decision

1. Generated apps have **one UI renderer**: vanilla JavaScript driven by manifests. No generated React and no second
   UI runtime.
2. **Schemas stay closed** (`additionalProperties: false`). Layered settings go in the explicit
   `defaults`/`overrides` envelope, not into opened objects.
3. **A new feature gets a typed key**, not an entry in a metadata bag. A misspelt untyped key validates and does
   nothing, and the coverage gate cannot see it.

## Consequences

- Adding a feature costs a schema change and its mirrors, the compiled model's writer and reader, and a corpus
  example. In return the validator catches spelling mistakes and the coverage gate sees every feature.
