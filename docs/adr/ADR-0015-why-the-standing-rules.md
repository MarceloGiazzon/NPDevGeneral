# ADR-0015 Why the standing repository rules exist

## Status

**ACCEPTED - 2026-12-22.** It records the reasons for rules already in force. The rules themselves are in `CLAUDE.md`.

## Context

`CLAUDE.md` is re-read on every model request, so it carries rules, not stories. The stories behind the hard-won
rules lived in a history file that left the repository on 2026-12-22. These are the reasons worth keeping.

## Decision

1. **A rule that matters is checked by a machine, and the limit only tightens.** "All gates green" was reported
   from one gate while other checkers were red: 11 of 42 checkers ran in no gate at all. So there is one command
   for "all gates", and every new checker must be run by one of the `run-*.ps1` scripts.
2. **Documents are not a database.** On 2026-08-11, 265 of 302 tracked `.md` files were read by nothing. A run with
   no memory saves its state as a document; once a script reads that document it can no longer be deleted. Moving
   files into folders did not reduce the count; a list that may only shrink did. So process documents are banned
   and no script reads Markdown.
3. **Identify things by what they contain, not by their name or place.** The repo root was found by folder name,
   which worked on one machine by coincidence and gave three different build roots in a fresh clone (REG-144).
4. **A claim of support needs a run of what the user runs.** Eight defects stood between a complete SQL dialect and
   a working MySQL or SQL Server app, each found only by building the real artifact. A scale ladder that had never
   been green was read as headroom; the real limit was the generator's own code (a JVM method takes at most 255
   parameters).
5. **Context is the cost of an AI session.** Measured 2026-08-30: 81% of weighted spend was re-reading context that
   was already built. That is why `CLAUDE.md` stays short and long command output goes to disk.

## Consequences

- A new standing rule comes with its check, or says why it cannot have one.
- The reason for a future rule goes next to the check that enforces it (script comment or ADR), not into a
  narrative file.
