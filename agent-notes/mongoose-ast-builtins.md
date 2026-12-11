# Mongoose AST builtins (parse_ast, unparse_ast, verb_ast, validate_ast)

Goal: implement parse_ast, unparse_ast, verb_ast, validate_ast in Banteng, matching Barn (C:/Users/Q/code/barn/builtins/ast.go).

Worktree: C:/Users/Q/code/banteng/.claude/worktrees/agent-a1cb2ef3f76440ac8 (branch worktree-agent-a1cb2ef3f76440ac8). Changes left uncommitted.
Note: the harness blocks writes to the main checkout path, so this note lives in the worktree at agent-notes/mongoose-ast-builtins.md.

## Findings (appended as I go)

- Barn reference: C:/Users/Q/code/barn/builtins/ast.go. Descriptors at ast.go:1523-1530 (parse_ast 1..1 {LIST}; verb_ast 2..2 {ANY,ANY}; validate_ast 1..1 {ANY}; unparse_ast 1..3 {LIST,ANY,ANY}).
  parse_ast: ast.go:577-599 (builtinParseAST); tree writer ast.go:34-553; sourceAST/astRaise ast.go:555-575.
  verb_ast: ast.go:1513-1521, verb lookup/permission shared with verb_code via readableDescribedVerb (barn/builtins/verbs.go:218-243).
  validate_ast: ast.go:1479-1486; tree builder ast.go:601-1477.
  unparse_ast: ast.go:1488-1511.
  Catalog: barn/builtins/catalog.go:270-273. Manifest feature.ast: barn/profile/manifest.go:176-183.
- Barn tests: C:/Users/Q/code/barn/tests/mongoose-conformance/builtins/{parse_ast,verb_ast,validate_ast,unparse_ast}.yaml (expected values taken from the Toast fork build). C:/Users/Q/code/moo-conformance-tests has NO tests of these builtins (grep hit only pygments in venvs).
- Mongoose DB use (barn/mongoose.db.new): $ast_utils (#12929) walk/find/calls/summary/rewrite consume parse_ast/verb_ast trees; tests call validate_ast(changed) and parse_ast(unparse_ast(changed)) round trips (e.g. db lines 80105308-80105419, 80033605-80033607, 79838040-79840339).
- Banteng parser facts: Ast.If keeps ElseIfs separately (elseif vs else+if needs no source scan); parser folds unary minus into Integer/Float literals (matches fork's folding); lone ';' is dropped; `x.:w` parses to StringLiteral(":w"); `$x` is PropertyAccess(ObjectLiteral(0), "x").
- Banteng pieces to reuse: variable spellings = bytecode/LayoutCompiler.variables(program) (predefined spellings NUM..ERR, player..iobjstr, INT..BOOL, true/false, then first spelling of each name in lexical walk) - same rule as Barn's compiler.NativeVariableNames. Compile diagnostics: MooCompiler.compileResult(source, catalog::known) with Diagnostic.display() ("Line N:  msg"), exactly what set_verb_code returns. Map key order: MapValue.Builder gives Toast's sorted order. Toast type names: vm/ErrorOps.typeName (private).
- Banteng MooUnparser.KEYWORDS lacks "break"/"continue" (Barn parser/token.go:257 has them); affects verb_code too (x.break vs x.("break")) - outside this task, reported only.
- Shared-code edits (code exists once): MooValue.Type.toastName() replaces vm/ErrorOps private typeName (ErrorOps now calls it); LayoutCompiler.Variables/variables() made public; MooParser.isIdentifier(String) added (lexes the string with MooLexer, so keyword/error-name rules come from the lexer's one switch); MooUnparser.operatorSpelling(Unary/BinaryOperator) public (was private binaryOperator + inline unary switch).
- Implementation: new src/main/java/world/mongoose/banteng/builtin/family/AstBuiltins.java (TreeWriter = Barn astWriter, TreeReader = Barn astBuilder, same checks/order/messages); registered last in BuiltinCatalog.buildManifest. VerbBuiltins: verb_code's lookup/permission code extracted to withReadableVerb (shared with verb_ast, as Barn shares readableDescribedVerb) and its line layout to codeLines (shared with unparse_ast); verb_code behaviour unchanged.

## Status
- All four builtins implemented and compiling. Tests: src/test/java/world/mongoose/banteng/vm/AstBuiltinsVmTest.java (9 tests; Barn yaml programs run as MOO code through the VM, expected values copied from Barn's yaml) all pass. BuiltinCatalogTest gained astBuiltinsHaveTheForkCallShapes (call shapes + E_ARGS arity) and verbAstIsTheTreeOfAVerbWithVerbCodesChecks (tree, equal to parse_ast(verb_code), unparse_ast(tree)==verb_code, index descriptor, empty verb {}, argument errors E_TYPE/E_TYPE/E_INVARG/E_VERBNF/E_VERBNF/E_ARGS/E_ARGS, E_PERM for unreadable, wizard read); both pass.
- BuiltinCatalogTest: 4 failures (cryptPreservesTheStockUnixVectorAndUnsupportedPrefixMarker, memoryUsageExposesToastStatmShapeToEveryProgrammer, missingCryptLibraryDoesNotDisableLibcBuiltins, numbersFamilyMatchesPinnedContractsAndSemantics) occur identically on the unmodified baseline: 107 tests, 4 failed (checked by stashing my changes with tagged stash "ast-builtins-agent-a1cb2ef3-baseline", running, then `git stash apply`). Dropping that stash entry was refused by the permission classifier; it is still on the shared stash stack (SHA 966ebd0b37c008ce56b3f3973eb464dc3d0d1b37) and is safe to drop.
- Finding (stack depth): the fork's 1000-level nesting limit needs about 1 MiB or more of Java stack. Probe: depth-998 unparse_ast passed on a default-size thread on Windows, failed with StackOverflowError in MooUnparser.Renderer.expression on an explicit 1 MiB thread after warm-up; validate and unparse both overflow at 512 KiB and on Gradle's test worker thread. Production moo-vm threads (runtime/PublicationScheduler.java:107, Thread.ofPlatform() default stack; Linux x64 default 1 MiB) can therefore throw StackOverflowError for trees near the limit, and Banteng has no StackOverflowError handling. Deep-tree tests run on an 8 MiB thread. The fix (VM thread stack size or -Xss) is outside these builtins; reported to caller.
- Full :test run in this worktree: 773 tests, 115 failed. 111 are NoSuchFileException for ../moo-conformance-tests/src/moo_conformance/_db/... (the worktree is one directory deeper than CI's sibling checkout, so the relative fixture path does not resolve); 4 are the baseline BuiltinCatalogTest crypt/libc failures above. None involve the AST code.
- Conformance: moo-conformance-tests has no tests for these builtins, so nothing to run there.

## Barn unparse_ast cases that differ (shared verb_code formatter, MooUnparser; not changed here)
Probe (temporary test, deleted) results against Barn unparse_ast.yaml:
- negative_literals_and_postfix_operands: Banteng `-5:foo(-1.x, -2.5[1], -y:bar(), 5, -5, 2 ^ -1);`, fork `(-5):foo((-1).x, (-2.5)[1], -y:bar(), 5, -5, 2 ^ -1);`. Banteng's text does not reparse to the same tree (MooUnparser.precedence treats a negative IntegerLiteral/FloatLiteral as primary). verb_code has the same bug. This breaks Mongoose's parse_ast(unparse_ast(tree)) round trip for such code.
- hand_built_tree_gets_the_parentheses_it_needs: `-3[1]` vs fork `(-3)[1]` (same cause); `x = 1 + 2 ? y = 1 + 2 | a ? b | c` vs fork `... | (a ? b | c)`.
- operand_spellings: `["a" -> 1]["a"]` vs `(["a" -> 1])["a"]`; `{@(a = b), @(c ? d | e)}` vs `{@a = b, @c ? d | e}`; `5.x` vs `5 .x` (Banteng's `5.x` would lex as a float).
- property_and_verb_names_that_are_not_identifiers: identical to the fork.
- MooUnparser.KEYWORDS lacks break/continue, so a property named "break" prints `x.break` where the fork prints `x.("break")`.
All other Barn unparse_ast cases (layout round trip, options, float/string spelling, hand-built trees, errors, nesting) pass.

## Unverified
- fail() truncates messages at 199 Java chars; Barn truncates at 199 bytes. Only differs for non-ASCII node type strings over 199 bytes.
- Not run against a real Mongoose database load or against Barn itself; expected values come from Barn's yaml (which Barn took from the Toast fork).
- Stack-depth behaviour on Linux 1 MiB threads inferred from the Windows probe, not run on Linux.
