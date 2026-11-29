# Value limits (server/limits.yaml, server/limits_concat_catchable.yaml)

## Goal
Make Banteng pass the failing tests in limits.yaml and limits_concat_catchable.yaml, matching ToastStunt.

## State
Baseline patch applied and committed locally as "baseline: main checkout state" (not pushed).
Builds. Before-fix run of limits.yaml + limits_concat_catchable.yaml: 22 failed, 48 passed
(21 target tests + known Windows-only test_task_seconds_ignore_synchronous_io_wait).

## Toast reference
- server.h:197-231 SERVER_OPTIONS_CACHED_MISC: max_list/map_value_bytes clamp to [1021, INT32_MAX-1021],
  <=0 -> max; max_string_concat clamp min 1021, <=0 -> MAX_STRING; sets stream_alloc_maximum = value+1.
- streams.cc:59-71 grow(): when stream exceptions enabled and newlen > stream_alloc_maximum, throws
  stream_too_big unless current+need < max (then clamps). So any builtin producing a string through a
  Stream with exceptions enabled fails once its length reaches max_string_concat+1.

- execute.cc:899-910 PUSH_ERROR_UNLESS_QUOTA: E_QUOTA raises when max_concat_catchable, else abort_task(ABORT_SECONDS).
- execute.cc:1108 OP_MAP_INSERT (map literal) checks SVO_MAX_MAP_VALUE_BYTES.
- execute.cc:1241-1256 OP_INDEXSET: list -> MAX_LIST_VALUE_BYTES, map source text -> MAX_MAP_VALUE_BYTES.
- execute.cc:2365/2382/2399 EOP_RANGESET: map/list/str limits.
- Suite commit e5b1e47 ("freeze map value authority") renamed tests to "*_uses_list_not_map_*": the
  oracle (WSL /root/src/toaststunt, profile ref aecc51e; WSL HEAD 03af4fa) behaves as if map indexset/rangeset
  use the list limit, contrary to the source text I read at C:/Users/Q/src/toaststunt HEAD b67f307. Checking
  against the oracle binary.
- Oracle check (WSL /root/src/toaststunt/build-release/moo, script scratchpad/vl-toast-wsl.sh, probe suite
  scratchpad/vlprobe/server/vlprobe.yaml): both target files pass 70/70 on Toast. Probes show Toast DOES
  use the map limit for map index-set (map limit 1 -> E_QUOTA at i=18), map literal (E_QUOTA), map
  range-set (E_QUOTA); list limit 1 does not affect map index-set (5072). So the "*_uses_list_not_map_*" and
  "map_literal_bypasses_*" names are misleading: on Toast they raise E_QUOTA in their first loop, from the
  map limit (1 -> clamped 1021). Toast source is right; follow execute.cc as written.
  value_bytes on Toast: [] 32, [1->1] 88, {} 32, {1} 48.

## Fix (diff on top of the local "baseline: main checkout state" commit)
- ValueLimits.java: shared option reader for max_list/map_value_bytes (server.h clamp), new
  enforceMapValueLimit, mapBytesError, enforceStringLimit; quota result (E_QUOTA vs seconds abort) in one place.
- IndexOps.setIndex / setRange: result checked via enforceCollectionLimit (list -> list limit, map -> map limit),
  pushed through ListOps.pushChecked (same E_QUOTA/abort routing as list splicing).
- ListOps.buildMap: one check per entry over the running value_bytes of the partial map, using the replaced
  binding returned by the new MapValue.Builder.replace (duplicate keys shrink/grow exactly as Toast's mapinsert).
  MapValue.EMPTY_MAP_BYTES / MAP_ENTRY_OVERHEAD_BYTES name the constants measure() already used.
- decode_binary: enforceListValueLimit on both result shapes.
- tostr, toliteral, strsub: enforceStringLimit on the result.
- encode_binary, chr: raw byte stream length checked (also when a later element is invalid, since Toast's stream
  throws first); encode_binary also checks the encoded result.
- value_hash, value_hmac: literal length checked before algorithm/key validation (crypto.cc order).

## After fix
limits.yaml + limits_concat_catchable.yaml: 1 failed, 69 passed (only test_task_seconds_ignore_synchronous_io_wait).

Full _tests/server + _tests/builtins with fix (scratchpad/vl-after-all.txt):
30 failed, 10637 passed, 120 skipped (24:13). Failure list in scratchpad/vl-after-fails.txt: crypt/bcrypt (13),
fileio (4), json_v2_migration_probe (3), spellcheck (2), memory_usage (1), checkpoint_operational (1),
startup_panic_live_waif_anon_roots (1), startup_repair_broken2-5 (4), test_task_seconds_ignore_synchronous_io_wait.
Baseline (same suites, baseline src/main; scratchpad/vl-before-all.txt, vl-before-fails.txt):
51 failed, 10616 passed, 120 skipped (23:17).
Diff of failure lists: 0 new failures after the fix; 21 fixed (exactly the 21 target limits tests).

## State
Done. Fix is uncommitted on top of local commit "baseline: main checkout state"; `git diff` shows only the fix;
the new test file and this note are untracked. Nothing pushed.

## Unit tests
src/test/java/world/mongoose/banteng/vm/ValueLimitsVmTest.java, 11 tests. Against baseline src/main: 10 fail;
mapLiteralSizesAReplacedKeyOnce passes on both (it guards against counting a replaced key twice).
With fix: 11/11 pass. vm.* + builtin.*: 412 tests, 2 failed (cryptPreservesTheStockUnixVector...,
memoryUsageExposesToastStatmShape... - the known Windows failures).
Note for test writers: a call with 2+ arguments builds its argument list through LIST_APPEND, which is checked
against max_list_value_bytes (as Toast's OP_LIST_ADD_TAIL), so string-limit tests must keep the list limit high.

## Divergences seen but not changed (not causes of these failures)
- Banteng reads $server_options limits live on every check (ValueLimits); Toast caches them at
  load_server_options() (functions.cc:527-549). A property change without load_server_options() takes effect
  at once in Banteng, not in Toast.
- max_string_concat <= 0 means Long.MAX_VALUE in ValueLimits.stringLengthError; Toast uses MAX_STRING
  (structures.h:304, INT32_MAX-1021). Unreachable in practice (Java byte arrays cap below that).
- Map literal entries are all evaluated before BUILD_MAP; Toast interleaves evaluation with OP_MAP_INSERT, so a
  side effect in a later entry happens before an earlier entry's E_QUOTA/E_TYPE in Banteng only.
- binary_hash/string_hmac/binary_hmac: Toast's limit there depends on the static binary_to_raw_bytes stream's
  history; not mirrored.

## Findings (causes, before fix)
1. Map index-set `m[k] = v` never checks max_map_value_bytes. Banteng IndexOps.java:263-269 (replaceIndex,
   MapValue branch) returns map.with(...) unchecked. Toast execute.cc:1249-1256 checks
   value_bytes(res) <= SVO_MAX_MAP_VALUE_BYTES, else PUSH_ERROR_UNLESS_QUOTA.
   Tests: indexset_on_map_uses_list_not_map_max_value_bytes, map_indexset_past_limit_{raises,aborts}.
2. List index-set `l[i] = v` never checks max_list_value_bytes. IndexOps.java:271-279. Toast execute.cc:1241-1247.
   Test: indexset_on_list_checks_max_value_bytes.
3. List and map range-set unchecked. IndexOps.java:337-344 (list), 345-372 (map). Toast execute.cc
   EOP_RANGESET 2365 (map limit), 2382 (list limit). Tests: rangeset_on_list_checks_max_value_bytes,
   rangeset_on_map_uses_list_not_map_max_value_bytes.
4. Map literal unchecked. ListOps.java:75-91 buildMap builds the whole map in one BUILD_MAP. Toast
   execute.cc:1096-1114 OP_MAP_INSERT checks each partial map against SVO_MAX_MAP_VALUE_BYTES.
   Test: map_literal_bypasses_map_value_bytes.
5. decode_binary() result unchecked. Toast list.cc:1535-1540 checks value_bytes(r) <= max list bytes, else
   make_space_pack(). Test: builtin_list_result_at_list_limit_is_allowed (over-limit decode_binary
   succeeded, then the 4832-byte result in the returned list literal tripped LIST_APPEND's check uncaught).
6. String builtins that build through a Toast Stream with TRY_STREAM never check max_string_concat in
   Banteng: strsub (list.cc:1060-1072), tostr (list.cc:1167-1182), toliteral (list.cc:1194-1206),
   encode_binary (list.cc:1577-1592), chr (list.cc:1606-1620), value_hash (crypto.cc:485-518: the
   toliteral of the argument), value_hmac (crypto.cc:654-700). Stream limit = streams.cc:59-71 with
   stream_alloc_maximum = max_string_concat+1, i.e. a built string longer than max_string_concat fails.
   Tests: strsub/toliteral/tostr/encode_binary_exceeds_limit, quota_errors_do_not_leak_memory (toliteral),
   chr/tostr/value_hash/value_hmac_past_* in limits_concat_catchable.yaml.
