---
id: bugs/price-add-gives-500-after-storing-the-row
type: bug
title: POST /admin/v1/prices answers 500 although the price was stored, when the refresh after it throws
status: active
severity: medium
tags: [cost, admin, postgres]
related: [systems/request-context-and-errors]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceAdminService.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceBook.kt
---

## Summary

`PriceAdminService.add` stores the row, then calls `book.refresh()`. A refresh that returns `false` is tolerated, but one that throws, as it does for a stored row that cannot be mapped, ends the call as a 500 after the row was committed.

## Symptom

Found in the COST-01 review. With a store whose `loadAll` throws, `add` threw `IllegalStateException` and the store held 1 row. Over HTTP the operator sees a failure, tries again, and each try adds a row that no route can remove.

## Root cause

`PriceAdminService.kt:42` does not catch. `PriceBook.refresh` maps only `StoreResult.Failed` to `false`; `StoreGuard` lets grammar and mapping errors through on purpose. `PriceCatalogRefresher.refresh` catches them, the admin path does not.

## Fix

`PriceAdminService.refreshBook` catches every `Exception` but `CancellationException` and `add` returns the stored row. Core logs nothing: `PriceCatalogRefresher` logs the ERROR when its next refresh reads the same rows and fails. A failure gone by then is not logged, and that refresh has loaded the price. An `Error` still ends the call.

The Symptom and Root cause lines describe the code before the fix. Commit: the COST-01 commit (Roadmap: COST-01).

## Prevention

`PriceAdminServiceTest`: `a refresh that throws still returns the stored row, or a retry would add another` and `a call cancelled in the refresh does not go on`.
