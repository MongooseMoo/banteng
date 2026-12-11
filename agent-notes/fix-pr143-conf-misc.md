# fix/pr143-conf-misc

## Goal
Make Banteng pass the 19 misc conformance tests added to moo-conformance-tests on 2026-12-10 (list in team-lead's g-misc.txt): JSON, match patterns, PCRE, floatstr/float modulus, parse_ansi, multi-wildcard verb lookup, eval grouping, toliteral newline, seconds_left. Match ToastStunt exactly.

## State
Started.

## Decisions and why
- JSON (JsonCodec.java). Toast references:
  - generate float: yajl_gen.c:241-254 `sprintf("%.15g")` (dbl_fmt, DBL_DIG) then append ".0" when no '.' and no 'e'.
  - \u escapes: yajl_encode.c:143-243 Utf32toUtf8 writes EVERY decoded byte as ~XX (ASCII too: a -> "~61"); lone high surrogate -> "?" and the next char is dropped; \b\f\n\r -> ~08 ~0C ~0A ~0D, \t raw tab.
  - comments: json.cc:571 cfg {allowComments = !strict, checkUTF8 = 1}; yajl_lex.c:440-475 `//` to newline, `/* */`; any other '/' is an error.
  - strings: yajl_lex.c:207-245 UTF-8 validated (lead-byte shape and continuation bytes only).
  - depth: json.cc:341-407 fails when opening an array/map while open containers >= max; max = server_int_option("json_max_parse_depth", 1000) (options.h:549), read live each call (json.cc:674).

## Surprises

## Next step
Read failures list.
