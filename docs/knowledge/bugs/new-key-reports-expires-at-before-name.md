---
id: bugs/new-key-reports-expires-at-before-name
type: bug
title: Creating a key with a bad name and a bad expires_at names expires_at, where it named name before COST-01
status: active
severity: low
tags: [admin, auth, errors]
related: [systems/auth-and-teams]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/AdminRequestReader.kt
---

## Summary

The `AdminMembers` extraction reads `expires_at` before `name`, so a body with both wrong gets another `param` and message than before.

## Symptom

Found in the COST-01 review. `AdminRequestReader.newKey` on `{"name":5,"expires_at":"x"}` gives `param: expires_at` (run in a throwaway test); the code before COST-01 evaluated `name(body)` first.

## Root cause

`newKey` binds `expiresAt` to a local before it calls `NewKey(name(body), expiresAt)`. Kotlin evaluates in that order.

## Fix

`AdminRequestReader.newKey` reads `name(body)` first again.

The Symptom and Root cause lines describe the code before the fix. Commit: the COST-01 commit (Roadmap: COST-01).

## Prevention

`AdminRouteTest`: `a bad name is reported before a bad expires_at`.
