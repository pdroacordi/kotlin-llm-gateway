---
id: bugs/trace-tree-test-counts-the-setup-requests-server-span
type: bug
title: TraceTreeTest fails now and then with "List has more than one element", from a setup request's late span
status: active
severity: medium
tags: [tests, tracing, flaky]
related: [bugs/mock-journal-entry-visible-after-the-response]
created: 2026-12-29
updated: 2026-12-29
source_files:
  - gateway-app/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/app/trace/TraceTreeTest.kt
---

## Summary

Two tests make a team through the admin API, call `tracing.reset()` and count the server spans of the next request. A server span can end after its response has arrived, so the last admin call's span can land after the reset.

## Symptom

Found in the review of CACHE-01, on 4 cores, with no change to the code. `java.lang.IllegalArgumentException: List has more than one element` at `TraceTreeTest.spansOf` (`server.single()`):

- "a limited team has a rate_limit span ..." (RL-01) failed one uncached run of all of `:gateway-app:test`.
- That test and "with the cache on, a miss has one span more ..." (CACHE-01) both failed in one run of `--tests '*TraceTree*' --tests '*Cache*'`; in four more runs the second failed once.

`TraceTreeTest` alone passed.

## Root cause

`spansOf` takes every SERVER span recorded since the reset, and nothing waits for the spans of the setup requests to end.

## Fix

Fixed in CACHE-01 (Roadmap: CACHE-01). `spansOf` waits for the server span that has the response's `x-request-id` and returns the spans of its trace only. No test there resets the recorder between requests any more, so the spans of the setup are always present: with the old `spansOf` that fails five of the tests every time.

Ten uncached runs of `--tests '*TraceTree*' --tests '*Cache*'` passed in a row.

## Prevention

A test that reads spans picks them by request ID or trace ID, never by what came after a reset.
