# Object property conformance

## Goal

Make these conformance files pass by matching ToastStunt exactly:

- objects/same_name_from_two_parents.yaml
- server/same_name_slots_dump_persistence.yaml
- builtins/create_lowers_empty_top_slot.yaml
- builtins/recycle_owner_reset.yaml

Plan: Q's order, as recorded in the lead agent's note fix-conformance-2027-01.md: "Bring this up to date with the latest conformance tests, make them all pass." The steps are this agent's, for the files the lead agent assigned.

`try.sh` and `objects_junit.sh` are in the session scratchpad; each copies the worktree to WSL, builds and runs what it is given.

- [x] Make the four target files pass: `try.sh banteng-conf-objects 2 <the four files>`. Done when no case fails. | Evidence: 54 passed, 0 failed.
- [x] Run the object, property, create, recycle, chparent, anonymous, WAIF and persistence files: `try.sh banteng-conf-objects 3 _tests/objects <137 files>`. Done when nothing fails that base-fails.txt does not list. | Evidence: 4254 passed, 20 failed, all 20 in base-fails.txt.
- [x] Add unit tests and run the touched classes: `objects_junit.sh '*WorldTxnTest' '*WorldTxnMultipleInheritanceTest' '*V17RoundTripTest' '*ArchitectureTest' '*MooVmTest.recycle*'`. Done when the build succeeds. | Evidence: BUILD SUCCESSFUL.
- [x] Confirm the child order after recycle on a real Toast server: `objects_toast.sh`. Done when it prints children(p) for a recycled middle child. | Evidence: with children a, t, b and t recycled, t's child k is last: {a, b, k}.
- [x] Run the whole conformance suite on the final code: `try.sh banteng-conf-objects 3`. Done when nothing fails that base-fails.txt does not list. | Evidence: run on the merged branch fix/conformance-2027-01 instead: 16392 passed, 0 failed.
- [x] Commit the code, tests and this note: `git commit`. Done when `git status --short` is empty. | Evidence: committed and merged into fix/conformance-2027-01.

## State

The four target files pass. See the plan for what is left.

## Decisions and why

Line numbers are in ToastStunt `src/`.

- An object has one value slot for every definition its ancestors make, by position: its own definitions, then each ancestor's in depth-first first-visit order (db_properties.cc:52 properties_offset, db_objects.cc DEFUNC ancestors). Two ancestors may define one name. The first slot is what the name means (db_properties.cc db_find_property); `WorldProperties.findByName` already returned the first, so a property read costs what it did.
- add_property, delete_property and a rename now change only the definition's own slot in each descendant, at its offset (insert_prop_recursively, remove_prop_recursively, db_rename_propdef). Nothing is matched by name. Only the definer and its descendants are checked for an existing definition (property_defined_at_or_below), so an unrelated second parent of a descendant does not refuse the add.
- chparent keeps the slots of every definer inherited before and after, and gives a new definer's slots the owner and permissions of the first parent it arrives through (relayout_properties). The old offsets are taken before the graph changes (dbpriv_snapshot_ancestry), and parents are laid out before children (dbpriv_fix_properties_after_chparent).
- New parents which define one name twice are refused (dbpriv_check_properties_for_chparent). This is why create, recreate and chparent below an object with two definitions give E_INVARG. With one parent the check is one comparison on the parent's cached name index.
- recycle moves the children one at a time through the same parent change (objects.cc bf_recycle). If one is refused, recycle gives E_INVARG, the object stays, and the children already moved stay moved.
- recycle then sets every object, verb and property owner naming the object to #-1 (db_objects.cc:1425 db_fixup_owners, on through options.h:513 SAFE_RECYCLE). Each property list remembers its distinct owners after the first recycle asks, so later recycles do not reread every slot.
- An anonymous create, and a create refused by its parents, lower max_object() by one when the top number is a recycled slot (bf_create, db_make_anonymous, db_set_last_used_objid).
- Loading reads a clear slot through the first parent with the same definer, not the same name (db_file.cc saves and loads slots by position).

## Surprises

- `WorldHistory.publish` took the larger of the old and new allocation boundaries, so a lowered boundary, including the one `reset_max_object()` sets, was undone by the commit. Fixed: a transaction which moved the boundary publishes it, and the object-number scan predicate now also covers the boundary.
- A recycle depends on records it did not read: one committed meanwhile may name the recycled number as owner. Likewise an anonymous child created meanwhile has the old property layout. Both are now conflicts in `WorldHistory`.
- Two unit tests expected recycle to put the children in the recycled object's place in its parent's child list. Toast removes and appends (db_change_parents: setremove, setadd), so the tests now expect the children at the end.

## Next step

Work the open plan steps in order.
