# Builtin conformance fixes, January 2027

Plan: agent-notes/fix-conformance-2027-01-builtins.md

- [x] Fix pcre_replace, curl, argon2, floatstr, prepositions, sqlite_open, listen. `try.sh banteng-conf-builtins 3 _tests/builtins/runtime_compatibility.yaml _tests/builtins/url_curl.yaml _tests/builtins/distance_unchecked_sum_of_squares.yaml _tests/builtins/sqlite_toast_parity.yaml _tests/builtins/verb_prep_spellings.yaml` Done when: only finally_suspension_discards_uncaught_report still fails (122 passed, 1 failed).
- [x] Fix command verb selection and the command's task_local. `try.sh banteng-conf-builtins 2 _tests/server/selected_verb_metadata.yaml _tests/server/command_verb_task.yaml` Done when: both files pass.
- [ ] Fix finally suspension, WAIF recycle of held WAIFs and lost WAIF updates. `try.sh banteng-conf-builtins 2 _tests/builtins/runtime_compatibility.yaml _tests/builtins/waif_recycle_discarded.yaml _tests/language/waif_fields_changed_by_other_tasks.yaml _tests/builtins/suspended_payload_lifetime.yaml` Done when: all pass except a test whose fix needs one of the four files this branch may not edit.
- [ ] Add JUnit tests for each changed behaviour. `./gradlew test --tests '<Class>'` Done when: every touched test class passes.
- [ ] Check for new failures. `try.sh banteng-conf-builtins 3 _tests/builtins _tests/generated_builtins _tests/command` and the waif, recycle and command server files. Done when: no failure that is absent from base-fails.txt.
- [ ] Complete this note and commit. `git status --short` Done when: the worktree is clean.

## Goal

Make Banteng match ToastStunt in the ten conformance files named for this branch: runtime_compatibility, url_curl, distance_unchecked_sum_of_squares, sqlite_toast_parity, verb_prep_spellings, selected_verb_metadata, command_verb_task, suspended_payload_lifetime, waif_recycle_discarded, waif_fields_changed_by_other_tasks. Not included: push, PR.

## State

See the plan. Runs are made with try.sh in the Linux copy.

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

## Next step

Work the first open plan step.
