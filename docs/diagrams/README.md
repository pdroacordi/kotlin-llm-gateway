# Diagrams

Mermaid inside Markdown, one diagram per file. GitHub renders them; there is no exported image to keep in sync. Updated through the `diagram-update` skill.

## Conventions

- File names by kind: `container-*.md` (services and stores), `sequence-*.md` (interactions over time), `state-*.md` (state machines), `er-*.md` (tables).
- Each file: a title, an `Updated:` line with the date and roadmap ID, the diagram, and at most a few lines of notes.
- Names in diagrams equal code names (`RateLimiterPort`, `gateway-app`), not prose.
- A part that is planned and not built is drawn dashed or marked "planned (ID)". Today every diagram shows the target design; items replace the target with what is built as they land.
- One screen per diagram. Past about 15 participants or 25 nodes, split it.

## Index

| Diagram | Shows | Updated |
|---|---|---|
| [container-overview](container-overview.md) | Services, stores and external providers | 2026-12-29 (target) |
| [container-modules](container-modules.md) | The Gradle module graph | 2026-12-29 (built) |
| [sequence-chat-completion](sequence-chat-completion.md) | The request pipeline of `/v1/chat/completions`, with auth, rate limits, the response cache, metering and the usage event | 2026-12-29 (target) |
| [sequence-anthropic-stream](sequence-anthropic-stream.md) | A stream through the Anthropic adapter, with the first chunk held | 2026-11-04 (built) |
| [sequence-agent-run](sequence-agent-run.md) | An agent run with tool calls, persisted step by step | 2026-11-03 (target) |
| [er-teams-and-keys](er-teams-and-keys.md) | The `teams` and `team_keys` tables, with the limits and the cache lifetime | 2026-12-29 (built) |
| [er-prices](er-prices.md) | The `model_prices` table | 2026-12-28 (built) |
| [er-usage-ledger](er-usage-ledger.md) | The `usage_ledger` table | 2026-12-28 (built) |
