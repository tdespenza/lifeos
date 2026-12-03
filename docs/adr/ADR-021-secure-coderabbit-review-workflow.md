# ADR-021: Use a least-privilege trust boundary for CodeRabbit review requests

## Status

Withdrawn

## Context

Every non-draft LifeOS pull request must receive one CodeRabbit full review for
each pull-request head commit, including pull requests opened from forks. A
fork's workflow cannot safely receive a write-capable token through the normal
`pull_request` event, while a `pull_request_target` workflow executes in the
context of the base repository and can write a pull-request conversation.

`pull_request_target` is therefore a security boundary: checking out or
executing pull-request code in that workflow could allow untrusted code to use
the repository token. The workflow must remain a small, auditable API-only
operation with explicit permissions and deterministic de-duplication.

## Decision

The CodeRabbit review-request workflow and its source-contract test have been removed.
No automated AI code review tool is configured. Required CI and branch-freshness checks
continue to gate merges.

## Consequences

Pull requests no longer request CodeRabbit reviews. Maintainers can still request
human review when needed.
