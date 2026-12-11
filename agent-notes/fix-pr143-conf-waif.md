# fix-pr143-conf-waif

## Goal
Make Banteng pass the 22 failing conformance tests in language/waif.yaml, builtins/waif_class_lifetime.yaml,
server/boot_keeps_tasks.yaml, language/map_authority.yaml, language/collection_assignment_observations.yaml
(suite moo-conformance-tests main at 2000742), matching ToastStunt.

## State
All 22 target tests pass locally (Windows): language/waif.yaml, builtins/waif_class_lifetime.yaml,
server/boot_keeps_tasks.yaml, language/map_authority.yaml, language/collection_assignment_observations.yaml
each run with no failures (only skips: feature "anonymous" absent from the stock profile, POSIX named
pipes on Windows). Committed on fix/pr143-conf-waif. Full-suite regression run and unit tests: see below.

## Decisions and why
- waif.yaml *_is_invarg / object_bytes_is_invind (9 tests): Toast `Var::is_object()` (include/structures.h:195)
  counts TYPE_WAIF, and `is_valid()` (db_objects.cc:536) reads the waif pointer as an Objid, so it is invalid.
  bf_verbs (verbs.cc:60), bf_verb_info (282), bf_verb_code (480), bf_respond_to (558), disassemble.cc:476,
  bf_ancestors (objects.cc:726), bf_chparent_chparents (570-586: both types, then validity), bf_recycle (810),
  bf_object_bytes (1041, E_INVIND) therefore give E_INVARG/E_INVIND for a waif. Banteng now does the same in
  VerbBuiltins, ObjectBuiltins, ServerBuiltins (descendants already did).
- waif_verb_call_prepends_one_colon_to_supplied_name: Toast execute.cc:2145-2150 always prepends one ':'
  to the supplied name for a waif receiver; call_verb2 env setup (execute.cc:775) strips one ':' for `verb`.
  Banteng MooVm skipped the prefix when the name already began with ':'; now always prepends.

- waif_class_lifetime (7 tests): Toast keeps WAIF slots lazily. waif.cc update_waif_propdefs (405-582) runs
  only from waif_get_prop (660), waif_put_prop (729), waif_bytes (838), write_waif (880). It (a) invalidates the
  waif (class := #-1, no slots, waif.cc:378-398) when the class object is gone, (b) otherwise remaps the
  waif's old propdef list onto the class's current list by name *pointer* identity (merge at 485-536).
  Pointer identity: add_property stores str_ref(name) (db_properties.cc:42); string literals are
  deduplicated per program (code_gen.cc add_literal 250-292, case-sensitive equality); at db load every
  string goes through str_intern (db_file.cc:1245-1255, db_io.cc:146, case-sensitive). So deleting ":x"
  and re-adding with the same literal before any access keeps the waif's value; re-adding with
  ":" + "x" clears it. The class cache (Object.waif_propdefs) is dropped by insert_prop2/remove_prop2
  (db_properties.cc:140, 311), chparent (db_properties.cc:972, db_objects.cc), and renamed in place by
  db_rename_propdef (db_properties.cc:248-292, waif.cc waif_rename_propdef 147-180).
  Banteng refreshed WAIF slots eagerly at each change matching names case-insensitively
  (WorldTxn.refreshWaifLayouts), which cannot show these lazy results.

- collection_assignment list_range_checks...: Toast execute.cc EOP_RANGESET (2308-2345) raises
  PUSH_TYPE_MISMATCH in order: value type != base type -> (1, value_type, base.type); non-collection base ->
  (3, base, LIST, MAP, STR); map with list/map bound -> 8 scalar types; list/str non-int bound -> (1, to-or-from, INT).
  IndexOps.setRange raised bare E_TYPE; now uses ErrorOps.typeMismatch in that order.
- map_authority non_ascii_case_variant_string_keys_stay_distinct: Toast equality()/compare() (utils.cc:418-476)
  use strcasecmp, ASCII-only. StringValue.equals/hashCode folded Unicode case, so MapValue's LinkedHashMap
  collapsed É and é while its lookup tree (ValueSemantics.compareStrings, ASCII) kept both: length() said 2.
  StringValue.equals/hashCode now fold ASCII bytes only, matching ValueSemantics.

- boot_keeps_tasks cause: LoginFlow.finishLogin called requireConnection on a connection that
  boot_player had already removed -> IllegalArgumentException "unknown connection #-3" on the worker
  thread, so the whole attempt (writes and the user_disconnected spawn) was dropped. Toast tasks.cc
  do_login_task (913-965) only associates a returned player while tq->connected; otherwise it just
  cleans up. finishLogin now returns the task output when the session is gone.
  (executeLoginAuthentication after a true do_blank_command has the same requireConnection on a
  booted connection; not reached by these tests, left as is.)
- WAIF design chosen (Toast-faithful, smallest change):
  * Name identity = Java String identity of the defining WorldProperty.name. MooCompiler dedupes string
    literals per program (like add_literal); StringValue.of(String) keeps that String so text()
    returns the literal's instance; add_property stores it unchanged.
  * WorldWaif slots already are "the waif's propdef list + values"; they are now reconciled lazily
    (WorldTxn.syncWaif) only on the Toast access points: property read/write (incl. .class/.owner),
    value_bytes, checkpoint write. Merge follows waif.cc:485-536 with == on names.
  * A waif whose class object is gone is invalidated on access: class becomes #-1 (WaifValue's class
    is now mutable, as Toast mutates w->_class in place, visible to toliteral/verb calls), slots dropped.
  * The checkpoint writer computes the reconciled slots (WaifPropdefs.reconcile) and writes class #-1 for
    a vanished class without mutating the live WAIF (Toast checkpoints in a forked child by default).
    The loader takes each class's WaifPropdefs.of() list (waif_after_loading); loaded property names
    are String.intern()ed and programs compiled at load intern their literals (str_intern during load).
  * Known deviation: Toast's in-place rename (waif_rename_propdef) reaches the WAIFs that hold the
    class's cached list; Banteng has no per-class cache, so it renames the slots of WAIFs whose slots name
    exactly the class's pre-rename propdefs. Toast also drops the cache on any property add/delete or
    chparent, even of non-WAIF properties, after which a rename would lose values for older WAIFs;
    Banteng does not model that drop. No test covers it.

## Surprises
- Banteng PUSH_STRING (MooVm.java:249) builds a fresh StringValue per execution, so literal identity
  is not observable today.

- boot_keeps_tasks: a do_login_command that calls boot_player(player) and returns without suspending
  lost every world write and user_disconnected; with suspend(0) it worked (the resumed task does not go
  through finishLogin). The exception only showed on the server's stderr, not in its log file.
- The shared Gradle cache briefly lost net.ltgt.errorprone and this sandbox cannot reach
  plugins.gradle.org; the build worked again once the plugin reappeared in the cache.

- Performance: syncWaif runs on every WAIF property access. WorldTxn memoizes each class's propdef list
  per working.objects() map instance, and syncWaif returns at once when the WAIF's slot names already are
  the class's propdefs (Toast's pointer-equal shortcut), so an up-to-date WAIF costs one list compare.
- Not modelled: suspended-task programs recompiled at load (DurableTaskCodec) do not intern their literals,
  where Toast's load-time str_intern would; only matters for WAIF propdef identity across a restart.

- Regression checks. Full local suite (-m "admission or conformance", Windows): 157 failed; none of the
  22 targets; 125 are in the CI failure list (scratchpad names.txt); the 32 others are Windows-local:
  crypt/bcrypt, fileio, memory_usage, spellcheck, ctime clamp, startup_repair_broken2-5 (also fail on the
  base commit e6e4d98 built locally) and toastcore lifecycle (fixture toastcore.db missing locally).
- Unit tests (:test, 821): 8 failed after the change. Updated for Toast behaviour:
  MooValueTest/ValueSemanticsTest asserted Java StringValue.equals folds Unicode (now ASCII, as Toast);
  WaifCallbackNamesTest called waif:(":probe")() expecting :probe (Toast calls ::probe; now uses
  waif:("probe")()); MooVmTest waif rename expected a WAIF whose class cache had been dropped by
  add_property before the rename to keep its value (Toast loses it: #8's cache is null at rename time,
  db_properties.cc insert_prop_recursively -> insert_prop2:140, waif.cc 147-180), now expects 1.
  The other 4 (OperationsCommandTest x2, crypt vector, memory_usage) fail identically on the base
  commit e6e4d98 on this Windows host (checked: same 4 of 120 in those two classes).

## Next step
Done for this task. CI on Linux will confirm; nothing pushed (not in scope).
Final local check after the last commit: waif.yaml 50 passed, waif_class_lifetime.yaml 15 passed,
boot_keeps_tasks.yaml 11 passed, map_authority.yaml 10 passed, collection_assignment_observations.yaml
6 passed, anonymous.yaml 2 passed, recycle.yaml 11 passed (rest skipped: anonymous feature / named pipes).
Report sent to main.
