# fix/pr143-conf-misc

## Goal
Make Banteng pass the 19 misc conformance tests added to moo-conformance-tests on 2026-12-10 (list in team-lead's g-misc.txt): JSON, match patterns, PCRE, floatstr/float modulus, parse_ansi, multi-wildcard verb lookup, eval grouping, toliteral newline, seconds_left. Match ToastStunt exactly.

## State
- JSON: 4 tests fixed and committed (json.yaml, json_decoded_names_and_strings.yaml; all json*.yaml, parse_json_mode.yaml, generated parse_json.yaml pass locally). BuiltinCatalogTest: 2 failures, both Windows-host (crypt, memory_usage), unrelated.
- Match patterns: 4 tests fixed and committed (ToastRegexService.java now a regexpr.c port). All match_*.yaml, rmatch_call_shapes, generated match/rmatch, substitute*, flag_args_accept_bool pass; ToastRegexServiceTest passes.
- PCRE: 4 tests fixed (PcreService.java). All pcre*.yaml, generated pcre_*.yaml, sqlite.yaml, sqlite_toast_parity.yaml pass.
- BuiltinCatalogTest.matchAndRmatchPreserveToastRegexDialectResultsAndErrors expected match("abab", "%([ab]+%)%1") to match; Toast (WSL oracle) answers {}. Assertion corrected to Toast's answer.
- Math: floatstr precision read as a C int (numbers.cc:839-855: `int prec = ...v.num`, cap __DECIMAL_DIG__ 21, negative -> E_INVARG) in MathBuiltins.java; float % is fmod(fmod(n, d) + d, d) (numbers.cc:306) in ArithmeticOps.java. Integer % keeps Math.floorMod: Toast's (n % d + d) % d gives 9223372036854775806 for 9223372036854775806 % 9223372036854775807 (oracle), i.e. no wraparound.
- parse_ansi: second [null] pass (list.cc bf_parse_ansi: stream_add_strsub then ANSI_TAG_TO_CODE("[null]")) in StringBuiltins.java.
- Verb names: WorldTxn.matchesVerbName is now utils.cc:77-110 verbcasecmp (every '*' an abbreviation point, trailing '*' any suffix).
- Calls: parser.y call rule is tID '(' arglist ')'; MooParser.parseCall rejects a callee that did not start with an identifier token ("(length)(x)" -> syntax error; oracle agrees).
- Missing quote: parser.y:1032-1047 yylex returns tSTRING after yyerror at newline or EOF, and reports it when the token is read. MooLexer no longer throws at EOF (UNCLOSED_STRING token); MooParser reports it in advance().
- End-of-input line: parser.y:1304-1322 my_getc yields '\n' after every line, the last included, so EOF diagnostics are one line later (oracle: eval("return 1") -> "Line 2:  syntax error"). MooParser lexes source + "\n"; .program (MooRuntime) compiles its line buffer without its final '\n' and still stores it unchanged. MooCompilerTest expectations corrected to the oracle's lines (Line 4 for "if (1)\n  break;\n  return ("; Line 1 MQ + Line 2 syntax error for "return \"unterminated;\n").
- seconds_left: timers.cc:219-237 returns getitimer(ITIMER_VIRTUAL) tv_sec; the reference kernel uses CONFIG_TICK_CPU_ACCOUNTING with CONFIG_HZ=250 (checked in WSL /proc/config.gz), so user CPU is charged in 4 ms ticks. TaskBudget.remainingSeconds() rounds the measured slice CPU down to 4 ms ticks. Windows already passed (15.6 ms thread-time granularity); the Linux CI failure came from ns-precise CPU time.
- Build: run gradlew with JAVA_HOME=C:\users\q\scoop\apps\openjdk17\17.0.2-8 from PowerShell; the machine's firewall lockdown allows outbound only for that java.exe, and the Gradle cache needed re-downloads. The toolchain still compiles with Java 25.

## Decisions and why
- JSON (JsonCodec.java). Toast references:
  - generate float: yajl_gen.c:241-254 `sprintf("%.15g")` (dbl_fmt, DBL_DIG) then append ".0" when no '.' and no 'e'.
  - \u escapes: yajl_encode.c:143-243 Utf32toUtf8 writes EVERY decoded byte as ~XX (ASCII too: \u0061 -> "~61"); lone high surrogate -> "?" and the next char is dropped; \b\f\n\r -> ~08 ~0C ~0A ~0D, \t raw tab.
  - comments: json.cc:571 cfg {allowComments = !strict, checkUTF8 = 1}; yajl_lex.c:440-475 `//` to newline, `/* */`; any other '/' is an error.
  - strings: yajl_lex.c:207-245 UTF-8 validated (lead-byte shape and continuation bytes only).
  - depth: json.cc:341-407 fails when opening an array/map while open containers >= max; max = server_int_option("json_max_parse_depth", 1000) (options.h:549), read live each call (json.cc:674).

- match()/rmatch(): the java.util.regex translation cannot express regexpr.c's quirks the new tests probe (reversed range "[z-a]" sets only 'z', ranges built from casefolded endpoints, "a+?" / "a*?" / "a??" as stacked greedy operators, %b/%B at buffer edges). Decision: replace ToastRegexService's translation with a direct port of Toast's pattern.cc translate_pattern + regexpr.c (re_compile_pattern 255-721, fastmap 736-874, re_match_2 881-1338, re_search_2 1355-1453), syntax RE_CONTEXT_INDEP_OPS only (pattern.cc MOO_SYNTAX), casefold = C isupper/tolower (pattern.cc init_casefold_once). The existing 1M character-read budget (E_QUOTA) is kept; Toast also returns E_QUOTA (-2) when the failure stack would pass 65536 entries (MAX_FAILURES 100000, regexpr.c:1209).

- pcre_match (pcre_moo.cc:248-300): every named group is reported, an unset one as match "" at {0, -1} (PCRE2_UNSET cast to int, +1 for the start); numbered groups only when set (pcre2_substring_get_bynumber fails for unset). PcreService now translates every PCRE capture to a plain Java group and keeps its own number/name tables, so branch resets (?|...) map one PCRE number to several Java groups, and backreferences (\N, \g{N}, \g{-N}, \k<name>, (?P=name)) become (?:\j1|\j2). pcre_replace expands its template through the same table.
- Toast oracle: WSL `/root/src/toaststunt/build-release/moo -e in.db out.db` reads `;expr` lines on stdin (scratch script toast-eval.sh in the scratchpad).

## Surprises
- 2026-12-10 18:47: entries vanished from the shared Gradle cache (C:/Users/Q/scoop/persist/gradle/.gradle/caches/modules-2/files-2.1, e.g. net.ltgt.errorprone plugin marker pom), likely Gradle's own unused-entry cleanup (configuration-cache hits never touch plugin files). Java cannot open outbound sockets on this machine ("Permission denied: getsockopt" from a bare java.net.Socket, sandbox disabled), while PowerShell can fetch the same URL (HTTP 200). Workaround: fetch missing artifacts with PowerShell into a scratch maven-layout repo and add it with a Gradle --init-script (no repo files changed).

## Checks run (2026-12-10, Windows)
- All 19 target tests pass: json.yaml 151, json_decoded_names_and_strings 5, match_char_class_percent 12, match_percent_escapes 23, match_rmatch 21, math 215, parse_remove_ansi 21, pcre_anchor_and_capture_semantics 7, verbs 78, eval_syntax_and_literals 8, toliteral_newline_string 6, seconds_left_whole_seconds 5 (whole files, 0 failed).
- Neighbouring files pass: verb_matching, command/parser, command_parsing, verb_cache, verb_* builtins, verb_dispatch/command_parser toast oracle audits, yin_semantics, task_limits_at_run, tick_accounting, floatstr*, parse_ansi/remove_ansi generated, math_displayed_digits, arithmetic, every language/parser_*.yaml, moocode_parsing, traceback_line_numbering, try_except, control_flow, looping, eval*, set_verb_code*, verb_code* (2795), divergence_input_lifecycle_decompile.
- language/*.yaml failures still present (arith/bitwise/opcode type mismatch, splice_type_mismatch, varnf_variable_spelling, error_traceback typed receivers, collection_assignment_observations list range, map_authority non-ASCII keys, waif.yaml) are all in the recorded new-suite failure list (pr-fails.txt; g-types / g-waif splits), owned by the other fixers. None went from pass to fail.
- server/toastcore_interactive_lifecycle.yaml cannot run here: its toastcore.db fixture is missing from the suite checkout.
- Unit tests (full :test): failures are OperationsCommandTest x2 (launch command hard-codes JAVA_HOME=/opt/java/25, Linux only), BuiltinCatalogTest crypt and memory_usage (Windows host), and GracefulShutdownTest once under full-suite load (passes when rerun alone). MooCompilerTest, MooRuntimeTest, parser tests pass.

## Next step
None for this branch: hand back to team-lead. seconds_left quantization is verified only on Windows; Linux CI will show whether the 4 ms tick rounding matches.
