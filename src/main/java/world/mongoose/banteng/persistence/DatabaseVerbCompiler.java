package world.mongoose.banteng.persistence;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.ArgSpec;
import world.mongoose.banteng.world.VerbPerms;
import world.mongoose.banteng.world.WorldVerb;

/** Compiles the numbered and anonymous verb programs stored in a database. */
public record DatabaseVerbCompiler(Predicate<String> knownBuiltin, Consumer<String> log) {
  static final DatabaseVerbCompiler PRESERVE_SOURCE = new DatabaseVerbCompiler(name -> true, message -> {});

  public DatabaseVerbCompiler {
    Objects.requireNonNull(knownBuiltin, "knownBuiltin");
    Objects.requireNonNull(log, "log");
  }

  /** Compiles a stored verb; {@code stored} is null when the database holds no program for it. */
  WorldVerb compile(long objectId, RawVerb verb, @Nullable String stored, int databaseVersion)
      throws IOException {
    StoredProgram loaded = load(stored == null ? "" : stored, databaseVersion,
        "#" + objectId + ":" + verb.names());
    int permissions = verb.permissions();
    try {
      return new WorldVerb(StringValue.of(verb.names()), verb.owner(), new VerbPerms(permissions & 15),
          ArgSpec.fromValue((permissions >> 4) & 3), verb.preposition(),
          ArgSpec.fromValue((permissions >> 6) & 3), loaded.source(), loaded.program(),
          stored == null ? WorldVerb.UNPROGRAMMED : databaseVersion);
    } catch (IllegalArgumentException error) {
      throw new IOException("invalid verb metadata: " + verb.names(), error);
    }
  }

  /** A program read from a database, with the source this server writes for it. */
  record StoredProgram(String source, BytecodeProgram program) {}

  /**
   * Compiles a program saved by a server of some language version; {@code name} names it in
   * warnings (Toast db_io.cc dbio_read_program).
   */
  StoredProgram load(String source, int languageVersion, String name) throws IOException {
    List<MooCompiler.Diagnostic> warnings = new ArrayList<>();
    BytecodeProgram program;
    try {
      program = new MooCompiler()
          .compileStored(source, languageVersion, knownBuiltin, warnings::add);
    } catch (IllegalArgumentException error) {
      throw new IOException("unparsable program: " + name, error);
    }
    for (MooCompiler.Diagnostic warning : warnings) {
      log.accept("PARSER: Warning in " + name + ":");
      log.accept("           " + warning.display());
    }
    return new StoredProgram(warnings.isEmpty() ? source : program.source() + "\n", program);
  }
}
