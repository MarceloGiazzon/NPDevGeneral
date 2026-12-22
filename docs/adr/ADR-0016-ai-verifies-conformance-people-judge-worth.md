# ADR-0016 AI verifies conformance; people judge fit and worth

## Status

**ACCEPTED - 2026-12-22**, recording owner verdicts of 2026-07-27.

## Context

Human testers are much scarcer than AI agents. The question was how far agents can replace them. Agents did find
real defects: a blind cold-start agent with no project context, a clean-runner reproduction in CI, and an
adversarial security review by an external AI (ADR-0009).

## Decision

1. **Use an AI agent when the question has a knowable right answer. Use a person when the question is whether the
   answer is worth having.**
2. An agent can check: does the documented path work, does it build on other hardware, are there security defects,
   did a change break something.
3. An agent cannot tell where a person would give up, or whether anyone would prefer this to what they use today.
   It can only partly tell whether a business the author did not choose fits the model language. An AI persona is
   not a participant.
4. Owner verdicts: automated external reproduction plus a blind external-AI operator run closes the
   "someone other than the author can reproduce it" requirement (REG-17). Sessions with real participants (E5)
   stay open, labelled as not done, until there are participants.

## Consequences

- No gate result and no AI verdict is reported as user validation or independent human review.
- Outreach work is not queued with engineering tasks: it has no done-condition an agent can execute, so it loses
  every priority contest there.
