---
id: bugs/span-no-leak-test-never-sends-the-admin-key
type: bug
title: SpanNoLeakTest asserts that the admin key is not exported, but no request in it carries the admin key
status: active
severity: low
tags: [testing, secrets, tracing]
related: [bugs/noleak-test-canary-key-never-reaches-the-adapter, bugs/gw-04-tests-pass-without-the-behaviour-they-name]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-app/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/app/trace/SpanNoLeakTest.kt
---

## Summary

The OBS-01 criterion "no admin key in the bytes POSTed to an OTLP receiver" is not tested. The assertion passes whatever the code does.

## Symptom

Found in the OBS-01 review. `SpanNoLeakTest.assertNoCanary` searches for `TestKeys.ADMIN_KEY` (`SpanNoLeakTest.kt:111`), but every request of that class sends a team key, a wrong key or none. `PathSpanNoLeakTest` does send `ADMIN_BEARER` (`:269`, `:270`) and searches only for `pathCanary`.

## Root cause

The canary is asserted in one class and in play in the other.

## Fix

`SpanNoLeakTest` sends one admin call with `TestKeys.ADMIN_BEARER` and one with a wrong key, and passes both to `assertNoCanary`. The 200 of the first proves that the real key was in play. The production code did not leak it and is unchanged.

The Symptom and Root cause lines describe the code before the fix. Commit: the OBS-01 commit (Roadmap: OBS-01).

## Prevention

The rule of [noleak-test-canary-key-never-reaches-the-adapter](noleak-test-canary-key-never-reaches-the-adapter.md): prove that each canary was in play before asserting its absence. Test: `SpanNoLeakTest` "the admin key and a refused one stay out, and the first was accepted".
