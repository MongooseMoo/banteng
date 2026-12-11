# fix-pr143-conf-types

## Goal
Make Banteng pass the 65 failing conformance tests in language/opcode_type_mismatch_error.yaml,
arith_type_mismatch_error.yaml, bitwise_type_mismatch_error.yaml, splice_type_mismatch.yaml,
varnf_variable_spelling.yaml, error_traceback.yaml and basic/types.yaml (toint/tofloat parsing),
matching ToastStunt exactly. Not included: push, PR.

## State
- Added ErrorOps.mapKeyMismatch / unhashable (the 8-type list Toast repeats at 4 sites, kept once).
- IndexOps: push-ref list index / map key, EOP_FIRST/LAST, range read base + bounds, range set
  base/value + bounds (shared rangeBoundsMismatch). OP_REF plain read and OP_INDEXSET stay plain
  E_TYPE like Toast.
- ListOps: list add-tail, splice check, list append, map insert.
- LoopOps: fork, for-in, for-range.
- ArithmeticOps: in, negate, complement, bitwise/shift, * - / %, comparisons (int/float mix stays
  plain: Toast numbers.cc:222 compare_numbers returns bare E_TYPE). `^` stays plain (EOP_EXP pushes
  do_power's error).
- PropertyOps: propertyTypeMismatch for get/put (Toast's odd expected type kept).
- LayoutCompiler variable registration order now follows Toast parser.y: for/while/fork/except
  variables registered after expressions and body (parser.y:154-231, :348); optional scatter
  target after its default (:777). This is also the slot order (find_id = find_or_add_name).
- toint/tofloat: new builtin/family/CNumberScan (glibc strtoimax/strtod in C locale) used by
  parse_number/parse_object/parse_float ports in ConversionBuiltins (numbers.cc:63/:82/:98).
  (Num)double cast follows x86-64 cvttsd2si (NaN/out of range -> Long.MIN_VALUE).
- Traceback: "(this == x)" only when vloc equals this (execute.cc:170 print_error_backtrace).
- Local run after first commit: opcode, arith, bitwise, splice, varnf, types all pass;
  error_traceback typed_receiver_waif still failed (verb shown as tb_raise, Toast shows
  :tb_raise since RUN_ACTIV.verbname = db_verb_names of the ":tb_raise" verb, execute.cc:738).
  Fixed: ErrorOps.tracebackFrame now reports frame.calledVerb (Toast make_stack_list
  execute.cc:478 uses stack[i].verb, ":tb_raise" for waifs) instead of the `verb` local, which
  the waif call strips of its colon and a verb may reassign. callers() already used calledVerb.
- Local Windows runs, all 7 target files pass. language/ and basic/: every failure is in the
  PR's CI list except basic/string crypt_hashes_string (Windows has no libc crypt: host/Crypt.java
  returns "*0"). Other dirs: new-vs-CI failures are only Windows host builtins (crypt, fileio,
  memory_usage, spellcheck, ctime); none mention Type mismatch / traceback / VARNF.
- conformance/promote_numbers.yaml (CI's second step, --promote-numbers=true): 3 passed.
- Unit tests (`:test --offline -x :errorprone-checks:compileTestJava -x :rewrite-recipes:*`;
  Maven is unreachable from this machine, "Permission denied: getsockopt"): MooVmTest
  breaksForLoopNamedByItsSecondVariable... asserted the old slot order (i=25, j=26); in Toast the
  body's `j` is registered before the loop's final action, so j=25, i=26. Test updated. Remaining
  4 failures are Windows host only, in code this change does not touch: OperationsCommandTest x2
  (launches documented commands through `bash -lc`, server exits 2), BuiltinCatalogTest crypt
  (no libc crypt) and memory_usage (no /proc statm).

## Decisions and why
- Shared mechanism: Banteng already has `ErrorOps.typeMismatch` (vm/ErrorOps.java), a port of Toast
  execute.cc:4130 type_mismatch_string / :4160 type_mismatch_value (expected = runtime codes with
  0x80 complex flag, got = type & TYPE_DB_MASK). Every E_TYPE site below calls it; no per-opcode copy.
- Toast type-mismatch sites (~/src/toaststunt, src/execute.cc), the types each reports:
  - OP_FOR_RANGE :1029  got = (to not int/obj ? to : from); expected int, obj
  - OP_MAP_INSERT :1105 got key; expected the 8 hashable types
  - OP_LIST_ADD_TAIL :1136, OP_LIST_APPEND :1158 (tail non-list ? tail : list); expected list
  - OP_CHECK_LIST_FOR_SPLICE :1281 expected list
  - comparisons :1336 got rhs; expected lhs type (runtime code, e.g. list 132, map 138)
  - OP_IN :1400 got rhs; expected list, map
  - arith * - / % :1455 got (lhs non-number ? lhs : rhs); expected int, float. Includes
    int/float mixes rejected inside do_multiply etc. (E_TYPE from numbers.cc).
  - OP_ADD :1515-1525 (already ported in ArithmeticOps)
  - unary minus :1578 expected int, float
  - OP_PUSH_REF :1727 map key (8 types) / :1736 list index int / :1746 base list,map(,waif if WAIF_DICT)
  - OP_RANGE_REF :1768 base list,map,str / :1775 map bounds 8 types / :1782 list bounds int
  - OP_GET_PROP :1899, OP_PUSH_GET_PROP :1951, OP_PUT_PROP :2006: incorrect = (name non-str ? name
    : obj); expected = incorrect==str ? obj : str (so `1.foo` says "expected string; got integer")
  - OP_FORK :2115 expected int, float
  - EOP_RANGESET :2327/:2329/:2337/:2345
  - EOP_FIRST :2431, EOP_LAST :2456 expected str, list, map
  - EOP_SCATTER :2497 expected list
  - EOP_FOR_LIST_1/2 :2670/:2732 expected str, list, map
  - bitwise & | ^ :2815, shifts :2862 got (lhs non-int ? lhs : rhs); complement :2888; expected int
  - OP_REF (plain index read) :1629 is PUSH_ERROR(E_TYPE): plain message, no detail.

## Surprises
- Lead assigned range-set type mismatches here (conf-waif-fixer drops its copy).
  language/collection_assignment_observations.yaml (incl. list_range_checks_replacement_then_upper_
  then_lower_bound, from g-waif.txt) passes with this branch's IndexOps.setRange/rangeBoundsMismatch:
  6 passed. The other g-waif.txt E_TYPE failures are waif builtin argument errors
  (E_INVARG/E_INVIND expected), not range-set, so they stay with conf-waif-fixer.
- server/ dir locally: 8 failures. 3 are in the PR's CI list (boot_keeps_tasks). 4 are
  startup_repair_broken2-5 (LambdaMooV5Reader.repairTopology throws "invalid hierarchy field
  types" instead of repairing and logging); persistence code is untouched by this branch, and these
  are not in the CI failure list, so they need a separate look. 1 is toastcore_interactive_lifecycle,
  whose fixture toastcore.db is missing from the local suite checkout.
- vm/ dir: 90 passed.

## Next step
Done: all 65 target tests pass locally (Windows). Lead to push and confirm on Linux CI.
