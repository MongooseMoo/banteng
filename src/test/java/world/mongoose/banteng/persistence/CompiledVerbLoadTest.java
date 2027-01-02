package world.mongoose.banteng.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import org.junit.jupiter.api.Test;

final class CompiledVerbLoadTest {
  @Test
  void persistedSourceCompilesWithoutReplacingItsSpelling() throws Exception {
    String source = " /* persisted comment */ return 7;";
    var verb = DatabaseVerbCompiler.PRESERVE_SOURCE.compile(0, new RawVerb("work", 1, 12, -1), source, 17);
    assertEquals(source, verb.programSource());
    assertFalse(verb.program().instructions().isEmpty());
  }

  @Test
  void invalidPersistedProgramIsAnIoFailure() {
    IOException error = assertThrows(IOException.class,
        () -> DatabaseVerbCompiler.PRESERVE_SOURCE.compile(0, new RawVerb("work", 1, 12, -1), "if (", 17));
    assertInstanceOf(IllegalArgumentException.class, error.getCause());
  }

  @Test
  void namesThatBecameKeywordsLaterAreRenamedAndWarnedOfOnce() throws Exception {
    java.util.List<String> log = new java.util.ArrayList<>();
    var compiler = new DatabaseVerbCompiler(name -> !name.equals("gone"), log::add);
    String source = """
        e_exec = 1;
        {?E_FILE = 2} = {};
        E_EXEC_ = gone();
        return {e_exec, E_FILE, this.E_INTRPT, this:E_FILE()};
        """;

    var old = compiler.compile(4, new RawVerb("work", 1, 12, -1), source, 4);

    assertEquals("""
        e_exec__ = 1;
        {?E_FILE_ = 2} = {};
        E_EXEC_ = call_function("gone");
        return {e_exec__, E_FILE_, this.("E_INTRPT"), this:("E_FILE")()};
        """, old.programSource());
    assertEquals(java.util.List.of(
        "PARSER: Warning in #4:work:",
        "           Line 1:  Renaming old use of new keyword: e_exec",
        "PARSER: Warning in #4:work:",
        "           Line 3:  Unknown built-in function: gone"), log);
    assertThrows(java.io.IOException.class,
        () -> compiler.compile(4, new RawVerb("work", 1, 12, -1), source, 17));
  }
}
