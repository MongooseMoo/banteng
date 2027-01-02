package world.mongoose.banteng.value;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;
import java.util.Map;
import java.util.Set;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.BooleanValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class MooValueTest {
  @Test
  void familyIsClosedOverExactlyTheAuthorizedValues() {
    assertTrue(MooValue.class.isSealed());
    assertEquals(
        Set.of(
            IntegerValue.class,
            BooleanValue.class,
            FloatValue.class,
            StringValue.class,
            ObjectValue.class,
            AnonymousObjectValue.class,
            WaifValue.class,
            ErrorValue.class,
            ListValue.class,
            MapValue.class,
            MooValue.NoneValue.class),
        Set.of(MooValue.class.getPermittedSubclasses()));
    assertEquals(
        List.of(0, 1, 2, 3, 4, 6, 9, 10, 12, 13, 14),
        List.of(MooValue.Type.values()).stream().map(MooValue.Type::code).toList());
  }

  @Test
  void anonymousObjectsUseReferenceIdentityAndTypeTwelve() {
    AnonymousObjectValue first = new AnonymousObjectValue();
    AnonymousObjectValue second = new AnonymousObjectValue();

    assertEquals(MooValue.Type.ANONYMOUS, first.type());
    assertFalse(first.isTruthy());
    assertEquals("*anonymous*", first.toLiteral());
    assertEquals(first, first);
    assertNotEquals(first, second);

    MapValue map = new MapValue(Map.of(first, new IntegerValue(1), second, new IntegerValue(2)));
    assertEquals(new IntegerValue(1), map.get(first).orElseThrow());
    assertEquals(new IntegerValue(2), map.get(second).orElseThrow());
    assertEquals(2, map.size());
  }

  @Test
  void booleansPreserveDistinctTypeTruthLiteralEqualityAndHashing() {
    assertEquals(MooValue.Type.BOOLEAN, BooleanValue.TRUE.type());
    assertTrue(BooleanValue.TRUE.isTruthy());
    assertFalse(BooleanValue.FALSE.isTruthy());
    assertEquals("true", BooleanValue.TRUE.toLiteral());
    assertEquals("false", BooleanValue.FALSE.toLiteral());
    assertEquals(BooleanValue.TRUE, BooleanValue.of(true));
    assertEquals(BooleanValue.FALSE, BooleanValue.of(false));
    assertNotEquals(BooleanValue.TRUE, BooleanValue.FALSE);
  }

  @Test
  void floatsPreserveNumericIdentityTruthHashingAndToastLiteralForm() {
    FloatValue positiveZero = new FloatValue(0.0);
    FloatValue negativeZero = new FloatValue(-0.0);
    FloatValue one = new FloatValue(1.0);
    FloatValue adjacent = new FloatValue(Math.nextUp(1.0));

    assertEquals(MooValue.Type.FLOAT, one.type());
    assertFalse(positiveZero.isTruthy());
    assertFalse(negativeZero.isTruthy());
    assertTrue(one.isTruthy());
    assertEquals(positiveZero, negativeZero);
    assertEquals(positiveZero.hashCode(), negativeZero.hashCode());
    assertNotEquals(one, adjacent);
    assertNotEquals(one.hashCode(), adjacent.hashCode());
    assertEquals("-0.0", negativeZero.toLiteral());
    assertEquals("11.0", new FloatValue(11.0).toLiteral());
    assertEquals("1.4142135623731", new FloatValue(Math.sqrt(2.0)).toLiteral());
    assertEquals("0.333333333333333", new FloatValue(1.0 / 3.0).toLiteral());
    assertEquals("3.33333333333333", new FloatValue(10.0 / 3.0).toLiteral());
    assertEquals("0.3", new FloatValue(0.1 + 0.2).toLiteral());
    assertEquals("2.71828182845905", new FloatValue(Math.E).toLiteral());
    assertEquals("123456789012345.0", new FloatValue(123456789012345.0).toLiteral());
    assertEquals("1.23456789012346e+15", new FloatValue(1234567890123456.0).toLiteral());
    assertEquals("10000000000.0", new FloatValue(1.0e10).toLiteral());
    assertEquals("4.94065645841247e-324", new FloatValue(Double.MIN_VALUE).toLiteral());
  }

  @Test
  void integersPreserveValueTruthLiteralEqualityAndHashing() {
    IntegerValue zero = new IntegerValue(0);
    IntegerValue seventeen = new IntegerValue(17);

    assertEquals(MooValue.Type.INTEGER, seventeen.type());
    assertFalse(zero.isTruthy());
    assertTrue(new IntegerValue(-1).isTruthy());
    assertEquals("17", seventeen.toLiteral());
    assertEquals(seventeen, new IntegerValue(17));
    assertEquals(seventeen.hashCode(), new IntegerValue(17).hashCode());
    assertNotEquals(seventeen, new IntegerValue(18));
  }

  @Test
  void stringsOwnTheirLatinOneBytes() {
    byte[] source = {(byte) 0xE9, 'A'};
    StringValue value = StringValue.of(source);
    source[0] = 0;

    assertArrayEquals(new byte[] {(byte) 0xE9, 'A'}, value.bytes());

    byte[] exposed = value.bytes();
    exposed[1] = 0;
    assertArrayEquals(new byte[] {(byte) 0xE9, 'A'}, value.bytes());
  }

  @Test
  void stringsEncodeAndDecodeLatinOneText() {
    StringValue value = StringValue.of("\u00e9A");

    assertArrayEquals(new byte[] {(byte) 0xE9, 'A'}, value.bytes());
    assertEquals("\u00e9A", value.text());
  }

  @Test
  void stringsCopyRawBytesThroughTheirFactory() {
    byte[] source = {(byte) 0xE9, 'A'};
    StringValue value = StringValue.of(source);
    source[0] = 0;

    assertArrayEquals(new byte[] {(byte) 0xE9, 'A'}, value.bytes());
    assertEquals("\u00e9A", value.text());
  }

  @Test
  void stringsFoldOnlyAsciiLettersLikeToastStrcasecmp() {
    StringValue upper = StringValue.of("Wizard");
    StringValue lower = StringValue.of("wIZARD");
    StringValue upperUtf8 = StringValue.of("À".getBytes(StandardCharsets.UTF_8));
    StringValue lowerUtf8 = StringValue.of("à".getBytes(StandardCharsets.UTF_8));
    StringValue invalidUpper = StringValue.of(new byte[] {(byte) 0xC0, 'A'});
    StringValue invalidLower = StringValue.of(new byte[] {(byte) 0xC0, 'a'});

    assertEquals(upper, lower);
    assertEquals(upper.hashCode(), lower.hashCode());
    assertNotEquals(upperUtf8, lowerUtf8);
    assertEquals(invalidUpper, invalidLower);
    assertEquals(invalidUpper.hashCode(), invalidLower.hashCode());
    assertNotEquals(
        StringValue.of(new byte[] {(byte) 0xC0}), StringValue.of(new byte[] {(byte) 0xE0}));
  }

  @Test
  void stringsPreserveTruthAndMooLiteralForm() {
    assertEquals(MooValue.Type.STRING, StringValue.of(new byte[0]).type());
    assertFalse(StringValue.of(new byte[0]).isTruthy());
    assertTrue(StringValue.of(new byte[] {'x'}).isTruthy());
    assertEquals(
        "\"hello\"", StringValue.of("hello").toLiteral());
    assertEquals("\"\\\"\\\\é\"", StringValue.of(new byte[] {'"', '\\', (byte) 0xE9}).toLiteral());
  }

  @Test
  void objectReferencesPreserveIdentityTruthAndLiteralForm() {
    ObjectValue system = new ObjectValue(0);

    assertEquals(MooValue.Type.OBJECT, system.type());
    assertFalse(system.isTruthy());
    assertEquals("#0", system.toLiteral());
    assertEquals(system, new ObjectValue(0));
    assertEquals(system.hashCode(), new ObjectValue(0).hashCode());
    assertNotEquals(system, new ObjectValue(1));
  }

  @Test
  void errorsExposeTheSupportedToastCodesAndAreFalse() {
    assertEquals(
        List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18),
        List.of(ErrorValue.values()).stream().map(ErrorValue::code).toList());
    for (ErrorValue error : ErrorValue.values()) {
      assertEquals(error, ErrorValue.fromCode(error.code()).orElseThrow());
      assertEquals(error.name(), error.toLiteral());
      assertFalse(error.isTruthy());
      assertEquals(MooValue.Type.ERROR, error.type());
    }
    assertTrue(ErrorValue.fromCode(-1).isEmpty());
    assertTrue(ErrorValue.fromCode(19).isEmpty());
    assertEquals("E_TYPE", ErrorValue.E_TYPE.toLiteral());
  }

  @Test
  void listsOwnAnImmutableSnapshotAndUseOneBasedAccess() {
    List<MooValue> source = new ArrayList<>(List.of(new IntegerValue(1), new IntegerValue(2)));
    ListValue value = new ListValue(source);
    source.set(0, new IntegerValue(99));

    assertEquals(new IntegerValue(1), value.get(1).orElseThrow());
    assertEquals(new IntegerValue(2), value.get(2).orElseThrow());
    assertTrue(value.get(0).isEmpty());
    assertTrue(value.get(3).isEmpty());
    assertThrows(
        UnsupportedOperationException.class, () -> value.elements().add(new IntegerValue(3)));
  }

  @Test
  void listsUseStructuralEqualityTruthLiteralFormAndConsistentHashing() {
    ListValue empty = new ListValue(List.of());
    ListValue value = new ListValue(List.of(new IntegerValue(1), new IntegerValue(2)));
    ListValue equal = new ListValue(List.of(new IntegerValue(1), new IntegerValue(2)));

    assertEquals(MooValue.Type.LIST, value.type());
    assertFalse(empty.isTruthy());
    assertTrue(value.isTruthy());
    assertEquals("{}", empty.toLiteral());
    assertEquals("{1, 2}", value.toLiteral());
    assertEquals(value, equal);
    assertEquals(value.hashCode(), equal.hashCode());
    assertNotEquals(value, new ListValue(List.of(new IntegerValue(2), new IntegerValue(1))));
  }

  @Test
  void mapsOwnTheirEntriesInKeyOrderWithRecursiveEqualityAndHashing() {
    LinkedHashMap<MooValue, MooValue> firstEntries = new LinkedHashMap<>();
    firstEntries.put(
        StringValue.of("Key"),
        new ListValue(List.of(new IntegerValue(1))));
    firstEntries.put(new FloatValue(0.0), new IntegerValue(2));
    MapValue first = new MapValue(firstEntries);

    LinkedHashMap<MooValue, MooValue> reversedEntries = new LinkedHashMap<>();
    reversedEntries.put(new FloatValue(-0.0), new IntegerValue(2));
    reversedEntries.put(
        StringValue.of("key"),
        new ListValue(List.of(new IntegerValue(1))));
    MapValue reversed = new MapValue(reversedEntries);

    assertEquals(MooValue.Type.MAP, first.type());
    assertTrue(first.isTruthy());
    assertFalse(new MapValue(Map.of()).isTruthy());
    assertEquals(first, reversed);
    assertEquals(first.hashCode(), reversed.hashCode());
    assertEquals(List.of(new FloatValue(0.0), StringValue.of("key")), List.copyOf(first.entries().keySet()));
    assertThrows(
        UnsupportedOperationException.class,
        () -> first.entries().put(new IntegerValue(3), new IntegerValue(4)));
  }

  @Test
  void mapsReplaceEqualScalarKeyObjectsInPlaceAndRejectCollectionKeys() {
    StringValue original = StringValue.of("Key");
    LinkedHashMap<MooValue, MooValue> initialEntries = new LinkedHashMap<>();
    initialEntries.put(original, new IntegerValue(1));
    initialEntries.put(new IntegerValue(9), new IntegerValue(9));
    MapValue initial = new MapValue(initialEntries);
    MapValue replaced =
        initial.with(
            StringValue.of("kEY"), new IntegerValue(2));

    assertEquals(2, initial.size());
    assertEquals(2, replaced.size());
    assertEquals(new IntegerValue(1), initial.get(original).orElseThrow());
    assertEquals(new IntegerValue(2), replaced.get(original).orElseThrow());
    assertArrayEquals(
        StringValue.of("Key").bytes(),
        ((StringValue) List.copyOf(initial.entries().keySet()).getLast()).bytes());
    assertArrayEquals(
        StringValue.of("kEY").bytes(),
        ((StringValue) List.copyOf(replaced.entries().keySet()).getLast()).bytes());
    assertEquals(new IntegerValue(9), List.copyOf(replaced.entries().keySet()).getFirst());
    assertThrows(
        IllegalArgumentException.class,
        () -> new MapValue(Map.of(new ListValue(List.of()), new IntegerValue(1))));
    assertThrows(
        IllegalArgumentException.class,
        () -> initial.with(new MapValue(Map.of()), new IntegerValue(1)));
  }

  @Test
  void bulkMapsPreserveLookupTopologyAndDetectToastEqualKeys() {
    MapValue.Builder builder = new MapValue.Builder();
    MapValue incremental = new MapValue(Map.of());
    List<MooValue> keys = List.of(
        new IntegerValue(9), StringValue.of("z"), StringValue.of("A"),
        new FloatValue(0.0), BooleanValue.TRUE, BooleanValue.FALSE,
        new AnonymousObjectValue(), new AnonymousObjectValue());
    for (int index = 0; index < keys.size(); index++) {
      MooValue key = keys.get(index);
      MooValue value = new IntegerValue(index);
      assertTrue(builder.add(key, value));
      incremental = incremental.with(key, value);
    }
    assertFalse(builder.add(StringValue.of("a"), new IntegerValue(100)));
    assertFalse(builder.add(new FloatValue(-0.0), new IntegerValue(100)));
    assertFalse(builder.add(keys.getLast(), new IntegerValue(100)));
    MapValue built = builder.build();
    assertEquals(incremental.orderedEntries(), built.orderedEntries());
    assertEquals(incremental.entries(), built.entries());
    builder.put(StringValue.of("later"), new IntegerValue(99));
    assertEquals(1, builder.build().size());
    assertEquals(keys.size(), built.size());
  }

  @Test
  void bulkMapUpdatesRetainNonTotalKeyReplacementOrder() {
    AnonymousObjectValue first = new AnonymousObjectValue();
    AnonymousObjectValue second = new AnonymousObjectValue();
    AnonymousObjectValue third = new AnonymousObjectValue();
    List<MooValue> keys = List.of(first, second, third, first,
        StringValue.of("Key"), StringValue.of("KEY"));
    MapValue incremental = new MapValue(Map.of());
    MapValue.Builder builder = new MapValue.Builder();
    for (int index = 0; index < keys.size(); index++) {
      MooValue value = new IntegerValue(index);
      incremental = incremental.with(keys.get(index), value);
      builder.put(keys.get(index), value);
    }
    MapValue built = builder.build();
    assertEquals(incremental.toLiteral(), built.toLiteral());
    assertEquals(incremental.orderedEntries(), built.orderedEntries());
  }

  @Test
  void bulkMapUpdatesPreserveNanDelimitedFloatOrdering() {
    FloatValue nan = new FloatValue(Double.NaN);
    List<MooValue> keys = List.of(new FloatValue(50), nan, new FloatValue(100),
        new FloatValue(0.0), new FloatValue(Double.NaN), new FloatValue(50),
        new FloatValue(-0.0), nan, new FloatValue(Double.POSITIVE_INFINITY));
    MapValue incremental = new MapValue(Map.of());
    MapValue.Builder builder = new MapValue.Builder();
    for (int index = 0; index < keys.size(); index++) {
      MooValue value = new IntegerValue(index);
      incremental = incremental.with(keys.get(index), value);
      builder.put(keys.get(index), value);
    }
    MapValue built = builder.build();
    assertEquals(List.copyOf(incremental.entries().entrySet()),
        List.copyOf(built.entries().entrySet()));
    assertEquals(incremental.orderedEntries(), built.orderedEntries());
  }

  @Test
  void changedCollectionsMatchRebuiltOnesAndLeaveTheirOriginalsAlone() {
    Random random = new Random(20270101);
    List<MooValue> pool = new ArrayList<>(List.of(StringValue.of("a"), StringValue.of("A"),
        StringValue.of("b"), new FloatValue(0.0), new FloatValue(-0.0), new FloatValue(2.5),
        BooleanValue.TRUE, new ObjectValue(3), ErrorValue.E_PERM,
        new AnonymousObjectValue(), new WaifValue(new ObjectValue(0), new ObjectValue(0))));
    for (int number = 0; number < 40; number++) {
      pool.add(new IntegerValue(number));
    }
    for (int round = 0; round < 60; round++) {
      MapValue map = new MapValue(Map.of());
      MapValue.Builder rebuilt = new MapValue.Builder();
      List<Map.Entry<MooValue, MooValue>> puts = new ArrayList<>();
      for (int step = 0; step < 80; step++) {
        MooValue key = pool.get(random.nextInt(pool.size()));
        MooValue value = pool.get(random.nextInt(pool.size()));
        MapValue before = map;
        String literal = before.toLiteral();
        List<Map.Entry<MooValue, MooValue>> entries = before.orderedEntries();
        map = before.with(key, value);
        puts.add(Map.entry(key, value));
        assertEquals(literal, before.toLiteral());
        assertEquals(entries, before.orderedEntries());
      }
      puts.forEach(put -> rebuilt.put(put.getKey(), put.getValue()));
      MapValue expected = rebuilt.build();
      assertEquals(expected.orderedEntries(), map.orderedEntries());
      assertEquals(
          List.copyOf(expected.entries().entrySet()), List.copyOf(map.entries().entrySet()));
      assertEquals(expected.size(), map.size());
      assertEquals(
          expected.valueBytesWithoutWaifProperties(), map.valueBytesWithoutWaifProperties());
      assertEquals(expected.containsWaifReferences(), map.containsWaifReferences());
      assertEquals(
          expected.containsCollectibleReferences(), map.containsCollectibleReferences());
      for (MooValue key : pool) {
        assertEquals(expected.get(key), map.get(key));
        assertEquals(expected.get(key, true), map.get(key, true));
      }

      ListValue list = new ListValue(pool);
      List<MooValue> model = new ArrayList<>(pool);
      for (int step = 0; step < 80; step++) {
        int index = random.nextInt(model.size());
        MooValue value = pool.get(random.nextInt(pool.size()));
        ListValue before = list;
        list = before.with(index, value);
        assertEquals(model, before.elements());
        model.set(index, value);
      }
      ListValue copied = new ListValue(model);
      assertEquals(copied, list);
      assertEquals(
          copied.valueBytesWithoutWaifProperties(), list.valueBytesWithoutWaifProperties());
      assertEquals(copied.containsWaifReferences(), list.containsWaifReferences());
      assertEquals(
          copied.containsCollectibleReferences(), list.containsCollectibleReferences());
    }
  }

  @Test
  void listsGrownFromOneBeginningDoNotSeeEachOther() {
    Random random = new Random(20270101);
    List<ListValue> lists = new ArrayList<>(List.of(new ListValue(List.of())));
    List<List<MooValue>> models = new ArrayList<>(List.of(List.of()));
    for (int step = 0; step < 3000; step++) {
      // Mostly the newest list, as a loop appends, and now and then an older one.
      int from = random.nextInt(4) == 0 ? random.nextInt(lists.size()) : lists.size() - 1;
      int other = random.nextInt(lists.size());
      List<MooValue> model = new ArrayList<>(models.get(from));
      MooValue value = new IntegerValue(step);
      if (random.nextInt(8) == 0 && models.get(other).size() < 20) {
        lists.add(lists.get(from).concatenate(lists.get(other)));
        model.addAll(models.get(other));
      } else if (!model.isEmpty() && random.nextInt(8) == 0) {
        int index = random.nextInt(model.size());
        lists.add(lists.get(from).with(index, value));
        model.set(index, value);
      } else {
        lists.add(lists.get(from).append(value));
        model.add(value);
      }
      models.add(model);
    }
    for (int index = 0; index < lists.size(); index++) {
      assertEquals(models.get(index), lists.get(index).elements());
      assertEquals(new ListValue(models.get(index)), lists.get(index));
      assertEquals(models.get(index).hashCode(), lists.get(index).elements().hashCode());
    }
  }

  @Test
  void collectibleReferenceSummaryFollowsFinalImmutableContents() {
    AnonymousObjectValue anonymous = new AnonymousObjectValue();
    WaifValue waif = new WaifValue(new ObjectValue(0), new ObjectValue(0));
    StringValue key = StringValue.of("key");
    ListValue pure = new ListValue(List.of(new IntegerValue(1), key,
        new ObjectValue(0), new MapValue(Map.of())));
    assertFalse(pure.containsCollectibleReferences());
    assertTrue(anonymous.containsCollectibleReferences());
    assertTrue(waif.containsCollectibleReferences());
    assertTrue(pure.append(anonymous).containsCollectibleReferences());
    assertTrue(pure.concatenate(new ListValue(List.of(waif))).containsCollectibleReferences());

    MapValue nested = new MapValue(Map.of(key, new ListValue(List.of(anonymous))));
    assertTrue(nested.containsCollectibleReferences());
    assertFalse(nested.with(key, pure).containsCollectibleReferences());
    assertTrue(nested.containsCollectibleReferences());
    assertTrue(new MapValue(Map.of(waif, pure)).containsCollectibleReferences());

    MapValue.Builder builder = new MapValue.Builder();
    builder.put(key, anonymous);
    builder.put(key, pure);
    assertFalse(builder.build().containsCollectibleReferences());
    builder.put(anonymous, pure);
    MapValue frozen = builder.build();
    assertTrue(frozen.containsCollectibleReferences());
    assertFalse(builder.build().containsCollectibleReferences());
    assertTrue(frozen.containsCollectibleReferences());
  }

  @Test
  void emptyMapMarkerIsFalseEqualToItselfAndNoMapKey() {
    MooValue none = MooValue.NoneValue.NONE;
    assertFalse(none.isTruthy());
    assertEquals(">>Unknown value<<", none.toLiteral());
    assertEquals(16, none.valueBytesWithoutWaifProperties());
    assertTrue(ValueSemantics.STANDARD.equal(none, none, true));
    MapValue map = new MapValue(Map.of());
    assertEquals(Optional.empty(), map.get(none));
    assertThrows(IllegalArgumentException.class, () -> map.with(none, none));
  }

  @Test
  void mapBuiltFromUnorderedEntriesKeepsKeyOrder() {
    Map<MooValue, MooValue> entries = new LinkedHashMap<>();
    for (String key : List.of("verb", "ANON", "args", "BOOL")) {
      entries.put(StringValue.of(key), new IntegerValue(1));
    }
    assertEquals("[\"ANON\" -> 1, \"args\" -> 1, \"BOOL\" -> 1, \"verb\" -> 1]",
        new MapValue(entries).toLiteral());
  }
}
