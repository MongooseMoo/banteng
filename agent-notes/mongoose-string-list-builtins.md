# Mongoose string/list builtins: substitute, encode_base64, decode_base64, slice, validate_string_lines

Worktree: C:/Users/Q/code/banteng/.claude/worktrees/agent-a2b07c305a689003f (branch worktree-agent-a2b07c305a689003f)
Note: the agent is isolated to its worktree, so this note lives at agent-notes/mongoose-string-list-builtins.md inside the worktree, not in the main checkout.

## Findings (appended as work proceeds)

### References read
- encode_base64: toaststunt/src/base64.cc:55-118, registered base64.cc:253 (1-2 args, STR, ANY). Input is a MOO binary string (binary_to_raw_bytes, utils.cc:708); bad `~XX` -> raise E_INVARG "Invalid binary string". Arg 2 truthy -> URL-safe alphabet `-_` and no `=` padding.
- decode_base64: base64.cc:158-248, registered base64.cc:254. Errors (all E_INVARG with message): char outside table ("Invalid character in encoded data"), non-'=' after '=' ("Pad character in encoded data"), >2 pads ("Too many pad characters"), len-pad==1 or (!safe && len%4) ("Invalid length"). Output is raw_bytes_to_binary (MOO binary string). Note: '=' is in both tables (value 90), so URL-safe also accepts '=' padding.
- slice: toaststunt/src/list.cc:859-943, registered list.cc:1778 (1-3 args, LIST, ANY, ANY).
- substitute: list.cc:1401-1458, check_subs_list list.cc:1368-1399, invalid_pair list.cc:1358-1366, registered list.cc:1788 (2 args, STR, LIST). Template ending in lone '%' or %<non-digit> -> E_INVARG; malformed subs -> E_INVARG.
- validate_string_lines: barn/builtins/lists.go:905-919, registered lists.go:934 (1 arg, LIST), catalog.go:268. E_TYPE for first non-string row, E_INVARG for first row containing LF or CR, else 1.
- Stash stash@{0} slice (ListBuiltins.sliceValues + BuiltinCatalogTest.sliceExtractsCallerColumnsStringsAndMapFields) checked against list.cc:859-943: same type checks, same error order (E_INVARG for non-int index element, E_RANGE for <=0 or past end, E_INVARG for row type mismatch), same default-value handling. Reused.
- Size limits: Toast base64 checks `(len/3)*4 > stream_alloc_maximum` (encode) and `(len/4)*3 > stream_alloc_maximum` (decode), where stream_alloc_maximum = max_string_concat + 1 (toaststunt/src/include/server.h:219-228); substitute's stream throws stream_too_big past it (streams.cc:59-71). Both map to E_QUOTA if max_concat_catchable else seconds abort. Banteng equivalent: ValueLimits.stringLengthError (ValueLimits.java:87).
- Barn gates validate_string_lines behind capability BarnExtensions (lists.go:934), which is in Barn's default set (barn/config/capabilities.go:25). Banteng has no capability system, so it is registered unconditionally.
- Conformance files: generated_builtins/{substitute,encode_base64,decode_base64,slice}.yaml, builtins/{substitute,substitute_validation,slice_call_shapes,encoding_call_shapes,algorithms}.yaml, server/{limits,limits_concat_catchable}.yaml. No conformance test for validate_string_lines.

### Implementation
- substitute: StringBuiltins.registerSubstitutionAndAnsi + substitute/substitutionBounds/invalidPair.
- slice, validate_string_lines: ListBuiltins.registerListEdits + sliceValues (from stash) / validateStringLines.
- encode_base64, decode_base64: BinaryBuiltins.registerBase64 (new; called from BuiltinCatalog.buildManifest after registerEncodeAndChr). decode mirrors Toast's loop literally (block/ar arrays), so URL-safe incomplete final blocks behave like Toast ("YWJjZ"->"abc", "YWJjZ="->"abce", "YWJj=="->"abcm" per algorithms.yaml).
- Tests: BuiltinCatalogTest REACHABLE_NAMES + sliceExtractsCallerColumnsStringsAndMapFields (stash), substituteExpandsMatchDataAndRejectsMalformedSubs, base64MatchesToastAlphabetsPaddingAndErrors, validateStringLinesRejectsNonStringsAndLineBreaksInRowOrder.

### Results
- `gradlew.bat :test --tests world.mongoose.banteng.builtin.BuiltinCatalogTest :installDist`: 111 tests, 107 passed, 4 failed. All four new tests pass. The 4 failures are cryptPreservesTheStockUnixVectorAndUnsupportedPrefixMarker, memoryUsageExposesToastStatmShapeToEveryProgrammer, missingCryptLibraryDoesNotDisableLibcBuiltins, numbersFamilyMatchesPinnedContractsAndSemantics; they fail on crypt/ctime/memory_usage host natives on this Windows machine and touch none of these builtins (not re-run on a clean baseline: unverified that they fail there too).
- Conformance needs JAVA_HOME = Java 25 (C:/Users/Q/scoop/apps/gradle/current/.gradle/jdks/eclipse_adoptium-25-amd64-windows.2); default java on PATH is 17. The shared moo-conformance-tests .venv was locked, so a private UV_PROJECT_ENVIRONMENT in the scratchpad was used.
- First run without profiles (9 yaml files): 347 passed, 17 failed, 1 skipped. Failures: 9 crypt_* in algorithms.yaml (Windows crypt host, not mine) and 8 slice_call_shapes str-index cases, which fail in the `skip_if: not feature.64bit` probe (ONLY_32_BITS option probe) because no target profile was given.
- Final run, same 9 files, with `--oracle-profile-manifest profiles/toast/stock-wsl-testdb.json` and a scratchpad copy of profiles/banteng/stock.json whose fixture_path points at the Windows Test.db (runtime_os kept "linux" because the gate rejects an oracle/target OS mismatch): 355 passed, 9 failed, 1 skipped. All 9 failures are crypt_* tests in algorithms.yaml (crypt returns E_INVARG on this Windows host; not one of these builtins). Every substitute, encode_base64, decode_base64 and slice case passed. Skip: test_task_cpu_seconds "Requires POSIX named pipes".
- server/limits.yaml + server/limits_concat_catchable.yaml filtered with `-k "substitute or base64 or admission"`: 9 passed, 0 failed (substitute_limit, substitute_exceeds_limit, encode_base64_limit, encode_base64_exceeds_limit, encode/decode_base64 past-limit abort and E_QUOTA cases, admission).
- Not run: the full conformance suite and the full gradle `check`; Linux CI not run (no commit/push per brief).

### Files changed (uncommitted)
- src/main/java/world/mongoose/banteng/builtin/BuiltinCatalog.java (1 line: BinaryBuiltins.registerBase64)
- src/main/java/world/mongoose/banteng/builtin/family/BinaryBuiltins.java
- src/main/java/world/mongoose/banteng/builtin/family/ListBuiltins.java
- src/main/java/world/mongoose/banteng/builtin/family/StringBuiltins.java
- src/test/java/world/mongoose/banteng/builtin/BuiltinCatalogTest.java
- agent-notes/mongoose-string-list-builtins.md (this note)

### Unverified
- The 4 failing BuiltinCatalogTest cases (crypt/ctime/memory_usage) were not run on a clean baseline on this machine.
- validate_string_lines has no conformance test; only the unit test and Barn source back it.
- Base64 size limit uses Banteng's ValueLimits.stringLengthError, which treats max_string_concat <= 0 as unlimited where Toast clamps to MAX_STRING. That difference already exists in Banteng and was left alone.
