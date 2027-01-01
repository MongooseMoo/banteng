package world.mongoose.banteng.world;

import java.util.Objects;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.value.MooValue.StringValue;

/**
 * An immutable persisted verb and its exact program source. {@code languageVersion} is the version
 * of the database the program was read from, as Toast's Program.version, or {@link #UNPROGRAMMED}.
 */
public record WorldVerb(
    StringValue namesValue, long owner, VerbPerms perms, ArgSpec dobj, int preposition, ArgSpec iobj,
    String programSource, BytecodeProgram program, int languageVersion) {
  /** The language version of a verb that has never been given a program. */
  public static final int UNPROGRAMMED = 0;
  /** The language version of every program compiled by this server. */
  public static final int CURRENT_VERSION = 17;

  /** Compiles code at a source-entry boundary, retaining its exact persisted spelling. */
  public WorldVerb(
      String names, long owner, VerbPerms perms, ArgSpec dobj, int preposition, ArgSpec iobj,
      String programSource) {
    this(names, owner, perms, dobj, preposition, iobj, programSource,
        new MooCompiler().compile(programSource));
  }

  /** Converts persisted name text to the verb's own MOO string. */
  public WorldVerb(
      String names, long owner, VerbPerms perms, ArgSpec dobj, int preposition, ArgSpec iobj,
      String programSource, BytecodeProgram program) {
    this(StringValue.of(names), owner, perms, dobj, preposition, iobj, programSource, program,
        programSource.isEmpty() ? UNPROGRAMMED : CURRENT_VERSION);
  }

  /** Creates a verb with its exact persisted metadata and source. */
  public WorldVerb {
    Objects.requireNonNull(namesValue, "namesValue");
    Objects.requireNonNull(perms, "perms");
    Objects.requireNonNull(dobj, "dobj");
    Objects.requireNonNull(iobj, "iobj");
    Objects.requireNonNull(programSource, "programSource");
    Objects.requireNonNull(program, "program");
  }

  /** Whether the verb was ever given a program, which may be an empty one. */
  public boolean programmed() {
    return languageVersion != UNPROGRAMMED;
  }

  /** Returns the verb names for persistence and textual lookup. */
  public String names() {
    return namesValue.text();
  }
}
