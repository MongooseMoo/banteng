package world.mongoose.banteng.persistence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;
import world.mongoose.banteng.world.PropertyPerms;
import world.mongoose.banteng.world.WorldAnonymousObject;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldSnapshot;
import world.mongoose.banteng.world.WorldWaif;

/** Several threads must read a database exactly as one does, wherever its parts happen to begin. */
final class V17StretchReadTest {
  private static final int OBJECTS = 60;
  private static final Charset LATIN1 = StringValue.charset();
  @TempDir private Path folder = Path.of("");
  private Path database = Path.of("");

  @BeforeEach
  void writeDatabase() throws IOException {
    List<WaifValue> waifs = new ArrayList<>();
    List<AnonymousObjectValue> anonymous = new ArrayList<>();
    Map<AnonymousObjectValue, WorldAnonymousObject> anonymousBodies = new LinkedHashMap<>();
    for (int index = 0; index < 5; index++) {
      AnonymousObjectValue value = new AnonymousObjectValue();
      anonymous.add(value);
      anonymousBodies.put(value,
          new WorldAnonymousObject("anonymous", 0, 0, 0, List.of(),
              List.of(property(new IntegerValue(0), false))));
    }
    Map<WaifValue, WorldWaif> waifBodies = new LinkedHashMap<>();
    Map<Long, WorldObject> objects = new LinkedHashMap<>();
    for (int id = 0; id < OBJECTS; id++) {
      // #9 and #33 are recycled, and only some objects bring a new WAIF.
      if (id == 9 || id == 33) {
        continue;
      }
      List<MooValue> values = new ArrayList<>();
      if (id % 3 == 0) {
        WaifValue waif = new WaifValue(new ObjectValue(id % 4), new ObjectValue(id));
        waifs.add(waif);
        waifBodies.put(waif, new WorldWaif(List.of()));
        values.add(waif);
      }
      values.add(waifs.get(id % waifs.size()));
      values.add(anonymous.get(id % anonymous.size()));
      values.add(new FloatValue(id / 7.0));
      // Lines that read like the start of an object, the last of them like a whole one.
      for (String line : List.of("#" + (id + 1), "#" + id + " recycled", "", "#7\r", "#7", "name", "0")) {
        values.add(StringValue.of(line));
      }
      objects.put((long) id,
          new WorldObject(id, "#" + (id + 2), 0, 0, -1, -1, List.of(), List.of(), List.of(),
              List.of(property(new ListValue(values), true))));
    }
    database = folder.resolve("parts.db");
    new LambdaMooV17Codec().writeAtomic(database,
        new WorldSnapshot(0, List.of(0L), objects, anonymousBodies, waifBodies),
        List.of(), List.of());
  }

  @ParameterizedTest
  @ValueSource(longs = {1, 2, 13, 100, 333, 1_000, 5_000, 1L << 40})
  void readsTheSameWhateverTheParts(long stretch) throws IOException {
    Path again = folder.resolve("again.db");
    LambdaMooV17Codec codec = new LambdaMooV17Codec();

    codec.writeAtomic(
        again, codec.read(database, stretch).world().snapshot(), List.of(), List.of());

    assertArrayEquals(Files.readAllBytes(database), Files.readAllBytes(again));
  }

  @ParameterizedTest
  @ValueSource(longs = {1, 100, 1_000})
  void reportsDamagedNumbersAsOneThreadDoes(long stretch) throws IOException {
    String text = Files.readString(database, LATIN1);
    Path damaged = folder.resolve("damaged.db");
    Files.writeString(damaged, text.replace("\n#50\n#52\n0\n", "\n#50\n#52\nx\n"), LATIN1);
    Path one = folder.resolve("one.db");
    Path several = folder.resolve("several.db");

    List<String> expected = reread(damaged, 1L << 40, one);

    assertEquals(1, expected.size());
    assertEquals(expected, reread(damaged, stretch, several));
    assertArrayEquals(Files.readAllBytes(one), Files.readAllBytes(several));
  }

  /** Writes what was read to another file, and returns what the log heard. */
  private static List<String> reread(Path from, long stretch, Path to) throws IOException {
    List<String> log = new ArrayList<>();
    LambdaMooV17Codec codec = 
        new LambdaMooV17Codec(new DatabaseVerbCompiler(name -> true, log::add));
    codec.writeAtomic(to, codec.read(from, stretch).world().snapshot(), List.of(), List.of());
    return log;
  }

  @Test
  void findsTheSameFaultAsOneThread() throws IOException {
    String text = Files.readString(database, LATIN1);
    List<String> broken = new ArrayList<>();
    for (String[] change : new String[][] {
        {"\n#40\n#42\n", "\n#41\n#42\n"}, {"\nc 15\n", "\nc 16\n"}, {"\nr 3\n", "\nr 300\n"}}) {
      assertTrue(text.contains(change[0]), change[0]);
      broken.add(text.replaceFirst(change[0], change[1]));
    }
    broken.add(text.substring(0, text.length() / 2));
    LambdaMooV17Codec codec = new LambdaMooV17Codec();
    Path file = folder.resolve("broken.db");
    for (String content : broken) {
      Files.writeString(file, content, LATIN1);
      String expected =
          assertThrows(IOException.class, () -> codec.read(file, 1L << 40)).getMessage();
      for (long stretch : new long[] {1, 100, 1_000}) {
        assertEquals(expected,
            assertThrows(IOException.class, () -> codec.read(file, stretch)).getMessage());
      }
    }
  }

  private static WorldProperty property(MooValue value, boolean defined) {
    return new WorldProperty("graph", value, 0, new PropertyPerms(1), false, defined);
  }
}
