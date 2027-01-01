package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.logging.ServerLog;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.StringValue;

final class CryptoBuiltinsTest {
  @Test
  void argon2VerificationSeparatesMismatchFromInternalFailure(@TempDir Path directory)
      throws Exception {
    List<MooValue> arguments =
        List.of(
            StringValue.of("$argon2id$v=19$m=8,t=1,p=1$c2FsdA$AQID"), StringValue.of("password"));
    Path logFile = directory.resolve("server.log");
    try (ServerLog log =
        ServerLog.open(System.Logger.Level.ERROR, Optional.of(logFile))) {
      BuiltinResult mismatch =
          CryptoBuiltins.argon2Verify(
              arguments,
              log,
              (password, salt, iterations, memory, parallelism, length) -> new byte[length]);
      assertEquals(new IntegerValue(0), ((BuiltinResult.Value) mismatch).value());

      BuiltinResult internalFailure =
          CryptoBuiltins.argon2Verify(
              arguments,
              log,
              (password, salt, iterations, memory, parallelism, length) -> {
                throw new IllegalStateException("engine failed");
              });
      assertEquals(ErrorValue.E_QUOTA, ((BuiltinResult.ErrorResult) internalFailure).error());
    }

    String logged = Files.readString(logFile);
    assertTrue(logged.contains("ARGON2 VERIFY: internal failure: IllegalStateException"));
    assertFalse(logged.contains("password"));
  }

  /** Messages and check order of libargon2 core.c validate_inputs. */
  @ParameterizedTest
  @CsvSource({
      "short, 3, 4096, 1, Salt is too short",
      "longenough, 3, 7, 1, Memory cost is too small",
      "longenough, 0, 4096, 1, Time cost is too small",
      "longenough, 3, 4096, 0, Too few lanes"})
  void argon2ReportsLibargon2sMessage(
      String salt, long iterations, long memory, long parallelism, String message) {
    assertEquals(
        BuiltinResult.value(new MapValue(Map.of(
            StringValue.of("error"), ErrorValue.E_INVIND,
            StringValue.of("message"), StringValue.of(message)))),
        CryptoBuiltins.argon2(List.of(StringValue.of("password"), StringValue.of(salt),
            new IntegerValue(iterations), new IntegerValue(memory), new IntegerValue(parallelism))));
  }
}
