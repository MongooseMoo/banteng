# Builtin conformance fixes, January 2027

Plan: agent-notes/fix-conformance-2027-01-builtins.md

- [x] Fix pcre_replace, curl, argon2, floatstr, prepositions, sqlite_open, listen. `try.sh banteng-conf-builtins 3 _tests/builtins/runtime_compatibility.yaml _tests/builtins/url_curl.yaml _tests/builtins/distance_unchecked_sum_of_squares.yaml _tests/builtins/sqlite_toast_parity.yaml _tests/builtins/verb_prep_spellings.yaml` Done when: only finally_suspension_discards_uncaught_report still fails (122 passed, 1 failed).
- [x] Fix command verb selection and the command's task_local. `try.sh banteng-conf-builtins 2 _tests/server/selected_verb_metadata.yaml _tests/server/command_verb_task.yaml` Done when: both files pass.
- [x] Fix finally suspension, WAIF recycle of held WAIFs and lost WAIF updates. `try.sh banteng-conf-builtins 2 _tests/builtins/runtime_compatibility.yaml _tests/builtins/waif_recycle_discarded.yaml _tests/language/waif_fields_changed_by_other_tasks.yaml _tests/builtins/suspended_payload_lifetime.yaml` Done when: all pass except a test whose fix needs one of the four files this branch may not edit.
- [x] Add JUnit tests for each changed behaviour. `./gradlew test --tests '<Class>'` Done when: every touched test class passes.
- [x] Check for new failures. `try.sh banteng-conf-builtins 3 _tests/builtins _tests/generated_builtins _tests/command` and the waif, recycle and command server files. Done when: no failure that is absent from base-fails.txt.
- [x] Complete this note and commit. `git status --short` Done when: the worktree is clean.

## Goal

Make Banteng match ToastStunt in the ten conformance files named for this branch: runtime_compatibility, url_curl, distance_unchecked_sum_of_squares, sqlite_toast_parity, verb_prep_spellings, selected_verb_metadata, command_verb_task, suspended_payload_lifetime, waif_recycle_discarded, waif_fields_changed_by_other_tasks. Not included: push, PR.

## State

Nine of the ten files pass. In suspended_payload_lifetime one test still fails: resume_value_keeps_nested_anonymous_and_waif_references_live. Its cause is in PublicationScheduler, which this branch may not edit. `resumeTask` (PublicationScheduler.java:326-371) moves the resumed value into `checkpointingWork` and a ready `Entry`, but `taskRoots` (PublicationScheduler.java:821) collects only `taskRegistry.snapshotsExcluding` (TaskRegistry.java:265), so a publication between the resume and the wake finds the anonymous object unreachable and finalizes it. The wake results held in `checkpointingWork`, `timedWork` and `ready` must be finalization roots too.

The run of _tests/builtins, generated_builtins, command, language, fork, objects, features, vm and nine server files has no failure that is absent from base-fails.txt or from a run of the unchanged build. base-fails.txt does not cover _tests/vm.

try.sh built stale code until 12:55 on 2027-01-01, so results from before then do not count. The ten files were rerun together after that, from sources identical to this branch: 125 + 14 + 4 passed, 1 failed (the resume test above). The wider run was also made after it.

## Decisions and why

- pcre_replace is a port of Toast's dependencies/pcrs.c and pcre_moo.cc:366-413 (`PcreSubstitution`).
- curl takes an options map as curl.cc parse_one_option and bf_curl do (`CurlBuiltin`, `NativeCurl`).
- argon2 reports libargon2's validation messages in its order (argon2.cc:40-47).
- floatstr prints the exact decimal digits, as printf does (numbers.cc:838-860).
- Prepositions parse as verbs.cc:143-153 and db_verbs.cc:120-181 do.
- sqlite_open honours `$server_options.sqlite_max_handles` (sqlite.cc:95-101, 220-226).
- listen checks the object before the descriptor; a negative port is E_QUOTA (network.cc:885-891, server.cc:3154-3171).
- A command looks for a verb that matches its arguments on player, room, dobj, iobj (tasks.cc:812-875, db_verbs.cc:304-341) and keeps do_command's task_local (tasks.cc:1620-1627).
- An uncaught error passes every except and runs every finally; a suspension in a finally drops its report (execute.cc:245-325, 536-572, 3103-3106).
- A recycled WAIF is freed alone; what it held is then queued in turn. `:recycle` runs once per WAIF (server.cc:661-687, utils.cc:179-181).
- WAIF bodies a transaction read or wrote are validated at commit, as objects are. They were not checked at all, so the later of two writers silently replaced the earlier one.

## Surprises

- glibc's getaddrinfo keeps the low 16 bits of a port above 65535; Banteng answers E_INVARG instead.
- Freeing a WAIF without a `:recycle` also freed every WAIF it referred to, even ones still in use elsewhere.

- A `break` or `continue` inside a try never runs the finally: MooCompiler compiles it to a plain jump and nothing creates a `VmSnapshot.Exit`. The unchanged build fails 113 tests of vm/leaving_blocks.yaml, most of them for this, and 38 of vm/callback_endings.yaml. Neither file was assigned to this branch.

## Next step

Make the resumed value a finalization root in PublicationScheduler, then run suspended_payload_lifetime.yaml.
