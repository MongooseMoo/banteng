# Anonymous value authority conformance failures

## Goal
Make Banteng pass `anon_scalar_truth_identity_relations_conversions_text_and_hash` and
`anon_queries_direct_index_and_map_range_endpoint` in moo-conformance-tests
`language/anonymous_value_authority.yaml`. No commit, push or PR.

## Findings

Baseline (committed master in this worktree, 32 suite files mentioning "anonymous"):
`6 failed, 532 passed, 209 skipped`. Failures: crypt_one_char_salt_randomizes_salt,
ctime_maxint_clamps_to_toast_year, the two target tests (both "expected success but got
error: MooError.E_TYPE"), panic_dump_preserves_live_task_roots_without_pending_root_promotion
(status 134), test_task_seconds_ignore_synchronous_io_wait (no POSIX named pipes).

1. Relational operators on two ANON values. Toast `execute.cc:1333-1355` (OP_LT/LE/GT/GE):
   only mismatched types, LIST and MAP raise E_TYPE; any other same-type pair that is not
   INT/OBJ/ERR/STR falls to `default:` with `comparison = 0`, so `<`/`>` give 0 and
   `<=`/`>=` give 1. Banteng `vm/ArithmeticOps.java` `compare(...)` (line ~332) treats only
   BOOL and WAIF as equal and returns empty (E_TYPE) for ANON.
   Fix: same-type pairs other than LIST/MAP that are not INT/OBJ/FLOAT/ERR/STR compare
   EQUAL (covers BOOL, WAIF, ANON as Toast does). After this, the first test passes.

2. `properties(anon)`. Toast `property.cc:42-61` bf_properties: `obj.is_object()` (OBJ,
   ANON, WAIF; structures.h:195) then lists the object's own propdefs, so an ANON child of a
   parent with properties returns `{}`. Banteng `builtin/family/PropertyBuiltins.java:151`
   accepted only ObjectValue and returned E_TYPE for ANON. Probe against a live Banteng
   showed `verbs(anon)` -> `{}`, `anon[1]` -> E_TYPE, `anon[1] = 2` -> E_TYPE and the map range
   `[anon -> "value"][anon..anon]` -> `[*anonymous* -> "value"]` already match, so
   `properties(anon)` was the only E_TYPE source in the second test.
   Fix: resolve ANON through `world.anonymousObject(...)` exactly as `VerbBuiltins.verbs`
   (VerbBuiltins.java:343) does, then the same owner/readable check and defined-propdef list.

## Unit tests (src/test/java/world/mongoose/banteng/vm/MooVmTest.java)
- `comparesTwoAnonymousValuesRelationallyAsTheSameDefaultZeroValue`
- `propertiesAndVerbsOfAnAnonymousChildListOnlyItsOwnDefinitions`
Both failed with the main-source changes reverted (`2 tests completed, 2 failed`) and pass
with them. Full `:test --tests 'world.mongoose.banteng.vm.*' --tests
'world.mongoose.banteng.builtin.*'` after the fix: `375 tests completed, 4 failed`, all host
failures: cryptPreservesTheStockUnixVectorAndUnsupportedPrefixMarker,
memoryUsageExposesToastStatmShapeToEveryProgrammer, missingCryptLibraryDoesNotDisableLibcBuiltins,
numbersFamilyMatchesPinnedContractsAndSemantics (ctime(0) at BuiltinCatalogTest.java:4361;
also fails with the fix reverted).

## Conformance after the fix (same 32 files)
`4 failed, 534 passed, 209 skipped`. Remaining failures: crypt_one_char_salt_randomizes_salt,
ctime_maxint_clamps_to_toast_year, panic_dump_preserves_live_task_roots_without_pending_root_promotion
(status 134), test_task_seconds_ignore_synchronous_io_wait. Both target tests pass.

## State
Uncommitted edits in the worktree only; no commit, push or PR.
