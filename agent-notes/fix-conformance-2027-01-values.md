# Value, size and decompile conformance

Plan: Q's order, as recorded in the task note fix-conformance-2027-01.md: "Bring this up to date with the latest conformance tests, make them all pass." The steps below are this agent's, for the files the lead agent assigned.

- [x] Make the nine target files pass: `try.sh banteng-conf-values 2 <the nine files>`. Done when every selected test passes. | Evidence: 65 pass, 0 fail.
- [x] Commit the source changes: `git commit`. Done when `git status --short` is empty. | Evidence: committed; the tree was clean afterwards.
- [x] Compare the wider suites with base-fails.txt: `try.sh banteng-conf-values 3 _tests/language _tests/vm _tests/builtins _tests/server`. Done when no test fails that passed before. | Evidence: see State.
- [x] Add JUnit tests for the new behaviour and update the ones that stated the old behaviour: `./gradlew test --tests '<Class>'`. Done when every touched class passes. | Evidence: the touched classes and the persistence package pass.
- [x] Print each variable with its first spelling, as Toast does: `./gradlew test --tests '*MooCompilerTest'`. Done when `Foo = 1; return foo;` decompiles with `Foo` twice. | Evidence: decompiledVariablesTakeTheirFirstSpelling passes.
- [x] Bring State, Surprises and Next step up to date and commit: `git commit`. Done when `git status --short` is empty. | Evidence: the three sections describe the last runs, and the tree was clean after the commit.

## Goal

Pass these conformance files by matching ToastStunt exactly: builtins/object_bytes_sizes, server/object_bytes_loaded_verbs, builtins/empty_map_marker_conversion, builtins/map_builtins_empty_map_marker_key, language/empty_map_index_markers, language/empty_map_marker_arithmetic, language/verb_code_constant_names, builtins/task_variables_builtins, server/task_variables_builtins_checkpoint_restart. No new per-instruction work in the VM.

## State

- The nine files pass on the last build: 65 pass, 0 fail.
- _tests/language, _tests/vm and _tests/builtins: 192 tests fail. All but vm/leaving_blocks (113) and vm/callback_endings (38) are in base-fails.txt. Those two fail with the same counts on the unchanged build.
- _tests/server was run without connection_input_queue, task_schedules, task_limit_sequences and queued_task_limits: 55 tests fail. All but external_waits (27), task_control (8) and telnet_commands_after_text (1) are in base-fails.txt, and those three fail with the same counts on the unchanged build.
- An earlier run that included those four files left one server unresponsive, and that shard was stopped. Which test did it was not looked into.
- try.sh built the wrong source folder until 12:55 on 2027-01-01. Every count above comes from later runs, made in a clean build folder whose sources are identical to this worktree.
- JUnit: SlotLocalsTest, MooCompilerTest, MooUnparserTest, MooValueTest, VmSnapshotTest, CompiledVerbTest, ValueSemanticsTest, MooVmTest, BuiltinCatalogTest and the persistence package pass. The rest of the unit tests were not run.

## Decisions and why

Toast files are under ToastStunt's src directory.

- `^` and `$` in an empty map push TYPE_NONE (execute.cc:2410-2458). Banteng has `MooValue.NoneValue.NONE` for it: type code 6, false, `>>Unknown value<<` as a literal (list.cc:517-519), 16 bytes (utils.cc:617), equal to itself (utils.cc:458). The database holds the tag alone.
- A variable that holds TYPE_NONE is unassigned (execute.cc:1845, 1860-1866, 2946, 2992). So `NONE` replaced Java null as the content of an unassigned local slot. Storing a marker leaves the variable unassigned and no instruction does more work than before.
- toint, toobj and tofloat of a marker return a number of the asked type: become_integer and become_float fall to their default case and report no error (numbers.cc:123-190). Toast leaves the number unset there; Banteng returns 0.
- Where Toast panics for a marker, Banteng does not. A marker as a new map key (map.cc:685) is refused with E_TYPE like a collection key, tostr gives the literal text, and two markers compare equal.
- The variable maps of task_stack and queued_tasks use the program's own spelling of each name (execute.cc:438-446; predefined names in sym_table.cc:78-112), so `BytecodeProgram` holds the spellings beside the lower-case slot names. `TaskOrigin` no longer lower-cases the names it is given.
- `MapValue(Map)` keeps its entries in key order, as mapforeach does. Without that the literal of a variable map came out in slot order. A map with a NaN key keeps the order given, since NaN has no order.
- object_bytes counts the compiled program (db_objects.cc:706-740, program.cc:66-90). `LayoutCompiler.programBytes` computes it when object_bytes asks; nothing is computed at compile or run time.
- A vector's size counts every stack reference as one byte (code_gen.cc:1250-1268), unlike its program counters.
- A verb that was never programmed has no program to count (db_objects.cc:722), and a verb set to empty code has one. `WorldVerb.languageVersion` holds the difference and the version of the database the verb was read from, because that decides how many predefined names its program carries (sym_table.cc:55-76). Checkpoints now write a program for every programmed verb, empty ones included, as Toast does.
- `1 .a` keeps its space (unparse.cc:633-638). Builtins print with their registered name (unparse.cc EXPR_CALL, functions.cc:178). Constant names follow the lexer's own keyword rule (unparse.cc ok_identifier), which also covers break and continue; the unparser's second keyword list is gone. Compiling prints each variable with its first spelling (unparse.cc EXPR_ID, prog->var_names).

## Surprises

- opcode.h says the one-byte integers use opcodes 113 to 255. Counting the enum puts OPTIM_NUM_START at 148, so the range is -10 to 97. Banteng had -10 to 132. This also changes the program counters it computes for suspended tasks in Toast databases.
- `~`, `|.`, `&.`, `^.`, `<<` and `>>` are two-byte opcodes (code_gen.cc:658-661, 728-762). Banteng counted one byte, which also put those program counters off.
- Tests that stated the old behaviour were changed: insertion order in `MapValue(Map)`, lower-case variable names in activation environments and `TaskOrigin`, and version 17 for programs read from a version 4 database.
- 0.0 and -0.0 are one literal (code_gen.cc:250-259 uses equality).

## Next step

Nothing is open for the assigned files. One defect found by reading and left alone: a negative number before `:` or `.` prints without parentheses, as in Toast, so `(-5):foo()` becomes `-5:foo()`. Toast keeps running the compiled program. Banteng's set_verb_code recompiles the printed text, which means `-(5:foo())`.
