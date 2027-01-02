package world.mongoose.banteng.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import org.junit.jupiter.api.Test;

final class SharedDbReaderInfrastructureTest {
  @Test
  void scannerOwnsTheSharedLineAndNumberContract() throws IOException {
    DbScanner input = input("2\n-3\n4.5\nexpected\n");

    assertEquals(2, DbScanner.readCount(input, "count"));
    assertEquals(-3, DbScanner.readLong(input, "long"));
    assertEquals(4.5, DbScanner.readDouble(input, "double"));
    DbScanner.requireExact(input, "expected", "marker");
    assertEquals(7, DbScanner.parseCount("7", "parsed count"));
    assertEquals(-8, DbScanner.parseInt("-8", "parsed int"));
    assertEquals(-9, DbScanner.parseLong("-9", "parsed long"));
  }

  @Test
  void scannerPreservesMalformedDiagnostics() {
    IOException negative =
        assertThrows(IOException.class, () -> DbScanner.parseCount("-1", "object count"));
    assertEquals("object count must not be negative", negative.getMessage());

    IOException invalid =
        assertThrows(IOException.class, () -> DbScanner.parseInt("no", "object count"));
    assertEquals("invalid object count: no", invalid.getMessage());
    assertTrue(invalid.getCause() instanceof NumberFormatException);

    IOException eof =
        assertThrows(
            IOException.class, () -> DbScanner.requiredLine(input(""), "program header"));
    assertEquals("unexpected end of file while reading program header", eof.getMessage());
  }

  @Test
  void v5ValuesAreEverythingButReferencesIntoTheDatabase() throws IOException {
    MooValue decoded = ValueTagDecoder.readV5(input("4\n2\n0\n7\n1\n8\n"));

    assertEquals(new ListValue(List.of(new IntegerValue(7), new ObjectValue(8))), decoded);
    IOException unsupported =
        assertThrows(IOException.class, () -> ValueTagDecoder.readV5(input("12\n0\n")));
    assertEquals("unsupported v5 value tag 12", unsupported.getMessage());
  }

  @Test
  void nestedCollectionsReachTheReaderOfDatabaseReferences() throws IOException {
    AnonymousObjectValue anonymous = new AnonymousObjectValue();
    AtomicLong decodedObjectId = new AtomicLong(-1);

    MooValue decoded = ValueTagDecoder.read(
        input("2\n10\n1\n2\nanon\n12\n17\n4\n0\n"), 4, (input, tag) -> {
          assertEquals(V17Format.ValueTag.ANONYMOUS, tag);
          decodedObjectId.set(DbScanner.readLong(input, "anonymous object reference"));
          return anonymous;
        });

    MapValue map = new MapValue(Map.of(string("anon"), anonymous));
    assertEquals(new ListValue(List.of(map, new ListValue(List.of()))), decoded);
    assertEquals(17, decodedObjectId.get());
  }

  @Test
  void damagedValuesKeepWhatCanBeRead() throws IOException {
    List<String> log = new ArrayList<>();
    DbScanner damaged = new DbScanner(new ByteArrayInputStream(
        "4\n9\n0\nabc\n0\n12x\n1\n 3\n9\n1.5x\n9\nabc\n55\n11\n2\nkey\n0\n99999999999999999999\n0\n7\n"
            .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)), log::add);

    assertEquals(new ListValue(List.of(new IntegerValue(0), new IntegerValue(12),
            new ObjectValue(3), new FloatValue(1.5), new FloatValue(0.0), new IntegerValue(0),
            string("key"), new IntegerValue(Long.MAX_VALUE), new IntegerValue(7))),
        ValueTagDecoder.readV5(damaged));
    assertEquals(List.of(
        "DBIO_READ_NUM: Bad number: \"abc\n\" at file pos. 10",
        "DBIO_READ_NUM: Bad number: \"12x\n\" at file pos. 16",
        "DBIO_READ_NUM: Bad number: \" 3\n\" at file pos. 21",
        "DBIO_READ_FLOAT: Bad number: \"1.5x\n\" at file pos. 28",
        "DBIO_READ_FLOAT: Bad number: \"abc\n\" at file pos. 34",
        "DBIO_READ_VAR: Unknown type (55) at DB file pos. 37"), log);
  }

  @Test
  void valuesMayBeNestedToAnyDepth() throws IOException {
    int depth = 200_000;
    MooValue value = ValueTagDecoder.readV5(input("4\n1\n".repeat(depth) + "0\n7\n"));

    for (int level = 0; level < depth; level++) {
      value = ((ListValue) value).elements().getFirst();
    }
    assertEquals(new IntegerValue(7), value);
  }

  @Test
  void programAndVerbRecordsPreserveTheirValues() {
    ProgramSlot slot = new ProgramSlot(12, 3);
    RawVerb verb = new RawVerb("look examine", 4, 5, 6);

    assertEquals(12, slot.objectId());
    assertEquals(3, slot.verbIndex());
    assertEquals("look examine", verb.names());
    assertEquals(4, verb.owner());
    assertEquals(5, verb.permissions());
    assertEquals(6, verb.preposition());
  }

  @Test
  void readsLatin1AndCarriageReturnsAcrossBufferBoundaries() throws IOException {
    String fullBuffer = "é".repeat(65535);
    try (DbScanner input = input(fullBuffer + "\r\n-2147483648\n+7\n-9223372036854775808")) {
      assertEquals(fullBuffer + "\r", DbScanner.requiredLine(input, "text"));
      assertEquals(Integer.MIN_VALUE, DbScanner.readInt(input, "int"));
      assertEquals(7, DbScanner.readInt(input, "int"));
      assertEquals(Long.MIN_VALUE, DbScanner.readLong(input, "long"));
      assertEquals("unexpected end of file while reading long",
          assertThrows(IOException.class, () -> DbScanner.readLong(input, "long")).getMessage());
    }
  }

  private static DbScanner input(String contents) {
    return new DbScanner(new ByteArrayInputStream(
        contents.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)));
  }

  private static StringValue string(String value) {
    return StringValue.of(value);
  }
}
