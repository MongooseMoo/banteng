package world.mongoose.banteng.persistence;

import world.mongoose.banteng.world.Checkpoint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import world.mongoose.banteng.value.MooValue;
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
import world.mongoose.banteng.world.ArgSpec;
import world.mongoose.banteng.world.PropertyPerms;
import world.mongoose.banteng.world.VerbPerms;
import world.mongoose.banteng.world.WorldAnonymousObject;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldSnapshot;
import world.mongoose.banteng.world.WorldTxn;
import world.mongoose.banteng.world.WorldVerb;
import world.mongoose.banteng.world.WorldWaif;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class V17RoundTripTest {
  @Test
  void reportsUnsupportedValueTagsInDatabaseVocabulary(@TempDir Path temporaryDirectory)
      throws IOException {
    Path checkpoint = temporaryDirectory.resolve("unsupported-value.db");
    Files.writeString(
        checkpoint,
        """
        ** LambdaMOO Database, Format Version 17 **
        0
        1 values pending finalization
        23
        """,
        StringValue.charset());

    IOException error =
        assertThrows(IOException.class, () -> new LambdaMooV17Codec().read(checkpoint));

    assertEquals(
        "unsupported v17 value tag 23 at pending finalization value 1", error.getMessage());
  }

  @Test
  void codecDiagnosticsDoNotExposeBuildProcessVocabulary() throws IOException {
    byte[] bytecode;
    try (var input =
        Objects.requireNonNull(
            LambdaMooV17Codec.class.getResourceAsStream("LambdaMooV17Codec.class"))) {
      bytecode = input.readAllBytes();
    }

    String constants = StringValue.of(bytecode).text();
    assertFalse(constants.contains("Phase 2"));
    assertFalse(constants.contains("unsupported v17 value type"));
  }

  @Test
  void acceptsTrailingBlankLinesAfterTheProgramSection(@TempDir Path temporaryDirectory)
      throws IOException {
    WorldObject root =
        new WorldObject(0, "root", 0, 0, -1, List.of(), List.of(), List.of(), List.of(), List.of());
    Path checkpoint = temporaryDirectory.resolve("trailing-blank.db");
    LambdaMooV17Codec codec = new LambdaMooV17Codec();
    codec.writeAtomic(
        checkpoint,
        new WorldTxn(List.of(), List.of(root)).snapshot(),
        List.of(),
        List.of());
    Files.writeString(
        checkpoint, "\n\n", StringValue.charset(), StandardOpenOption.APPEND);

    assertEquals(1, codec.read(checkpoint).world().snapshot().objects().size());
  }

  @Test
  void roundTripsTrailingRecycledPermanentSlots(@TempDir Path temporaryDirectory)
      throws IOException {
    WorldObject root =
        new WorldObject(0, "root", 0, 0, -1, List.of(), List.of(), List.of(), List.of(), List.of());
    WorldTxn world =
        new WorldTxn(List.of(), List.of(root), Map.of(), Map.of(), List.of(), 3);
    Path checkpoint = temporaryDirectory.resolve("trailing-recycled.db");
    LambdaMooV17Codec codec = new LambdaMooV17Codec();

    codec.writeAtomic(checkpoint, world.snapshot(), List.of(), List.of());
    WorldSnapshot restored = codec.read(checkpoint).world().snapshot();

    assertEquals(3, restored.lastUsedObjectId());
    assertEquals(world.snapshot().objects(), restored.objects());
    String checkpointText = Files.readString(checkpoint, StringValue.charset());
    assertTrue(checkpointText.contains("#3 recycled\n"));
  }

  @Test
  void roundTripsTheSlotsOfTwoDefinitionsOfOneName(@TempDir Path temporaryDirectory)
      throws IOException {
    WorldTxn world =
        new WorldTxn(
            List.of(),
            List.of(
                new WorldObject(
                    0, "first", 0, 0, -1, List.of(), List.of(), List.of(2L), List.of(), List.of()),
                new WorldObject(
                    1, "second", 0, 0, -1, List.of(), List.of(), List.of(2L), List.of(), List.of()),
                new WorldObject(
                    2,
                    "child",
                    0,
                    0,
                    -1,
                    List.of(0L, 1L),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of())));
    try (WorldTxn transaction = world.begin()) {
      PropertyPerms perms = new PropertyPerms(0);
      assertTrue(transaction.addProperty(1, "q", new IntegerValue(2), 0, perms).isOk());
      assertTrue(transaction.writeObjectProperty(2, "q", new IntegerValue(7)).isOk());
      assertTrue(transaction.addProperty(0, "q", new IntegerValue(1), 0, perms).isOk());
      assertTrue(transaction.commit().isCommitted());
    }
    Path checkpoint = temporaryDirectory.resolve("same-name.db");
    LambdaMooV17Codec codec = new LambdaMooV17Codec();

    codec.writeAtomic(checkpoint, world.snapshot(), List.of(), List.of());
    WorldTxn restored = codec.read(checkpoint).world();

    assertEquals(world.snapshot().objects(), restored.snapshot().objects());
    try (WorldTxn transaction = restored.begin()) {
      assertEquals(Optional.of(new IntegerValue(1)), transaction.readObjectProperty(2, "q"));
      assertTrue(transaction.deleteProperty(0, "q").isOk());
      assertEquals(Optional.of(new IntegerValue(7)), transaction.readObjectProperty(2, "q"));
    }
  }

  @Test
  void roundTripsLastMoveMetadata(@TempDir Path temporaryDirectory) throws IOException {
    Map<MooValue, MooValue> entries = new LinkedHashMap<>();
    entries.put(string("time"), new IntegerValue(1_725_000_000L));
    entries.put(string("source"), new ObjectValue(4));
    MapValue lastMove = new MapValue(entries);
    WorldObject moved =
        new WorldObject(
            0,
            "moved",
            0,
            0,
            -1,
            lastMove,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    Path checkpoint = temporaryDirectory.resolve("last-move.db");

    LambdaMooV17Codec codec = new LambdaMooV17Codec();
    codec.writeAtomic(
        checkpoint,
        new WorldTxn(List.of(), List.of(moved)).snapshot(),
        List.of(),
        List.of());

    WorldObject restored =
        Objects.requireNonNull(codec.read(checkpoint).world().snapshot().objects().get(0L));
    assertEquals(lastMove, restored.lastMove());
  }

  @Test
  void roundTripsOrderedMultipleParents(
      @TempDir Path temporaryDirectory) throws IOException {
    WorldObject firstParent =
        new WorldObject(
            5, "first", 0, 5, -1, List.of(), List.of(), List.of(8L), List.of(), List.of());
    WorldObject child =
        new WorldObject(
            8,
            "child",
            0,
            8,
            -1,
            List.of(5L, 20679L),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    WorldObject secondParent =
        new WorldObject(
            20679,
            "second",
            0,
            20679,
            -1,
            List.of(),
            List.of(),
            List.of(8L),
            List.of(),
            List.of());
    WorldTxn world = new WorldTxn(List.of(), List.of(firstParent, child, secondParent));
    Path checkpoint = temporaryDirectory.resolve("multiple-parents.db");

    LambdaMooV17Codec codec = new LambdaMooV17Codec();
    codec.writeAtomic(checkpoint, world.snapshot(), List.of(), List.of());
    WorldSnapshot restored = codec.read(checkpoint).world().snapshot();

    assertEquals(List.of(5L, 20679L), Objects.requireNonNull(restored.objects().get(8L)).parents());
    assertEquals(List.of(8L), Objects.requireNonNull(restored.objects().get(5L)).children());
    assertEquals(List.of(8L), Objects.requireNonNull(restored.objects().get(20679L)).children());
  }

  @Test
  void restoresWorldAndTaskStateWithByteStableAtomicOutput(@TempDir Path temporaryDirectory)
      throws IOException {
    WorldSnapshot expected = world().snapshot();
    Path first = temporaryDirectory.resolve("first.db");
    Files.writeString(first, "old checkpoint", StringValue.charset());
    LambdaMooV17Codec codec = new LambdaMooV17Codec();

    codec.writeAtomic(first, expected, List.of(), List.of());
    Checkpoint restored = codec.read(first);

    assertEquals(expected.players(), restored.world().snapshot().players());
    assertEquals(expected.objects(), restored.world().snapshot().objects());
    assertEquals(List.of(), restored.tasks());

    Path second = temporaryDirectory.resolve("second.db");
    codec.writeAtomic(
        second, restored.world().snapshot(), restored.tasks(), restored.activeConnections());
    assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(second));

    Checkpoint repeated = codec.read(first);
    assertEquals(restored.world().snapshot(), repeated.world().snapshot());
    assertEquals(restored.tasks(), repeated.tasks());
  }

  @Test
  void preservesWaifAliasesAndAnonymousAliasesAndCycles(@TempDir Path temporaryDirectory)
      throws IOException {
    WaifValue firstWaif = new WaifValue(new ObjectValue(0), new ObjectValue(0));
    WaifValue secondWaif = new WaifValue(new ObjectValue(0), new ObjectValue(0));
    AnonymousObjectValue firstAnonymous = new AnonymousObjectValue();
    AnonymousObjectValue secondAnonymous = new AnonymousObjectValue();
    Map<MooValue, MooValue> identityMap = new LinkedHashMap<>();
    identityMap.put(firstWaif, string("first waif"));
    identityMap.put(secondWaif, string("second waif"));
    identityMap.put(firstAnonymous, string("first anonymous"));
    identityMap.put(secondAnonymous, string("second anonymous"));
    ListValue graph =
        new ListValue(
            List.of(
                firstWaif,
                secondWaif,
                firstAnonymous,
                secondAnonymous,
                new MapValue(identityMap)));
    WorldObject root =
        new WorldObject(
            0,
            "root",
            0,
            0,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(property("graph", graph), property("other", new IntegerValue(0))));
    Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects = new LinkedHashMap<>();
    anonymousObjects.put(
        firstAnonymous,
        new WorldAnonymousObject(
            "first",
            0,
            0,
            0,
            List.of(new WorldVerb(
                "ping",
                0,
                new VerbPerms(13),
                ArgSpec.THIS,
                -1,
                ArgSpec.THIS,
                "return 1;\n")),
            List.of(
                new WorldProperty("graph", graph, 0, new PropertyPerms(1), true, false),
                new WorldProperty("other", secondAnonymous, 0, new PropertyPerms(1), false, false))));
    anonymousObjects.put(
        secondAnonymous,
        new WorldAnonymousObject(
            "second",
            0,
            0,
            0,
            List.of(),
            List.of(
                new WorldProperty("graph", graph, 0, new PropertyPerms(1), true, false),
                new WorldProperty("other", firstAnonymous, 0, new PropertyPerms(1), false, false))));
    WorldSnapshot world =
        new WorldSnapshot(0, List.of(0L), Map.of(0L, root), anonymousObjects);
    LambdaMooV17Codec codec = new LambdaMooV17Codec();
    Path first = temporaryDirectory.resolve("first.db");

    codec.writeAtomic(first, world, List.of(), List.of());
    WorldSnapshot restored = codec.read(first).world().snapshot();

    ListValue restoredGraph =
        assertInstanceOf(
            ListValue.class,
            Objects.requireNonNull(restored.objects().get(0L)).properties().getFirst().value());
    WaifValue restoredFirstWaif =
        assertInstanceOf(WaifValue.class, restoredGraph.elements().get(0));
    WaifValue restoredSecondWaif =
        assertInstanceOf(WaifValue.class, restoredGraph.elements().get(1));
    AnonymousObjectValue restoredFirstAnonymous =
        assertInstanceOf(AnonymousObjectValue.class, restoredGraph.elements().get(2));
    AnonymousObjectValue restoredSecondAnonymous =
        assertInstanceOf(AnonymousObjectValue.class, restoredGraph.elements().get(3));
    MapValue restoredMap = assertInstanceOf(MapValue.class, restoredGraph.elements().get(4));
    assertEquals(string("first waif"), restoredMap.get(restoredFirstWaif).orElseThrow());
    assertEquals(string("second waif"), restoredMap.get(restoredSecondWaif).orElseThrow());
    assertEquals(
        string("first anonymous"), restoredMap.get(restoredFirstAnonymous).orElseThrow());
    assertEquals(
        string("second anonymous"), restoredMap.get(restoredSecondAnonymous).orElseThrow());
    assertSame(
        restoredSecondAnonymous,
        Objects.requireNonNull(restored.anonymousObjects().get(restoredFirstAnonymous))
            .properties()
            .get(1)
            .value());
    assertSame(
        restoredFirstAnonymous,
        Objects.requireNonNull(restored.anonymousObjects().get(restoredSecondAnonymous))
            .properties()
            .get(1)
            .value());
    assertEquals(
        "return 1;\n",
        Objects.requireNonNull(restored.anonymousObjects().get(restoredFirstAnonymous))
            .verbs()
            .getFirst()
            .programSource());
  }

  @Test
  void preservesWaifPropertySlotsAndBackreferences(@TempDir Path temporaryDirectory)
      throws IOException {
    WaifValue waif = new WaifValue(new ObjectValue(7), new ObjectValue(1));
    ListValue aliases = new ListValue(List.of(new ObjectValue(7), waif, waif));
    WorldObject root =
        new WorldObject(
            1,
            "root",
            4,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(property("values", aliases)));
    WorldObject waifClass =
        new WorldObject(
            7,
            "waif class",
            0,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(new WorldProperty(
                ":marker",
                new IntegerValue(0),
                1,
                new PropertyPerms(0),
                false,
                true)));
    WorldWaif body =
        new WorldWaif(
            List.of(new WorldProperty(
                ":marker",
                new IntegerValue(7),
                1,
                new PropertyPerms(0),
                false,
                false)));
    WorldSnapshot world =
        new WorldSnapshot(
            0,
            List.of(1L),
            Map.of(1L, root, 7L, waifClass),
            Map.of(),
            Map.of(waif, body));
    LambdaMooV17Codec codec = new LambdaMooV17Codec();
    Path first = temporaryDirectory.resolve("waif-first.db");

    codec.writeAtomic(first, world, List.of(), List.of());
    Checkpoint firstCheckpoint = codec.read(first);
    WorldSnapshot firstRestored = firstCheckpoint.world().snapshot();
    ListValue firstAliases =
        assertInstanceOf(
            ListValue.class,
            Objects.requireNonNull(firstRestored.objects().get(1L)).properties().getFirst().value());
    WaifValue firstReference =
        assertInstanceOf(WaifValue.class, firstAliases.elements().get(1));
    assertSame(firstReference, firstAliases.elements().get(2));
    assertEquals(new ObjectValue(7), firstReference.classObject());
    assertEquals(
        new IntegerValue(7),
        Objects.requireNonNull(firstRestored.waifs().get(firstReference))
            .properties()
            .getFirst()
            .value());

    try (WorldTxn transaction = firstCheckpoint.world().begin()) {
      transaction.writeWaifProperty(firstReference, "marker", new IntegerValue(42));
      assertEquals(new IntegerValue(42), transaction.readWaifProperty(firstReference, "marker").orElseThrow());
      assertEquals(true, transaction.commit().isCommitted());
    }
    Path second = temporaryDirectory.resolve("waif-second.db");
    codec.writeAtomic(second, firstCheckpoint.world().snapshot(), List.of(), List.of());
    WorldSnapshot secondRestored = codec.read(second).world().snapshot();
    ListValue secondAliases =
        assertInstanceOf(
            ListValue.class,
            Objects.requireNonNull(secondRestored.objects().get(1L)).properties().getFirst().value());
    WaifValue secondReference =
        assertInstanceOf(WaifValue.class, secondAliases.elements().get(1));
    assertSame(secondReference, secondAliases.elements().get(2));
    assertEquals(
        new IntegerValue(42),
        Objects.requireNonNull(secondRestored.waifs().get(secondReference))
            .properties()
            .getFirst()
            .value());
  }

  @Test
  void restoresInvalidatedWaifFromMongoose(@TempDir Path temporaryDirectory) throws IOException {
    String raw;
    try (var input = Objects.requireNonNull(
        getClass().getResourceAsStream("/mongoose-invalidated-waif.txt"))) {
      raw = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
    }
    List<String> fields = raw.lines().toList();
    WaifValue waif = new WaifValue(new ObjectValue(Long.parseLong(fields.get(1))),
        new ObjectValue(Long.parseLong(fields.get(2))));
    WorldObject root = new WorldObject(1, "root", 4, 1, -1, -1,
        List.of(), List.of(), List.of(), List.of(property("value", waif)));
    WorldSnapshot world = new WorldSnapshot(0, List.of(1L), Map.of(1L, root), Map.of(),
        Map.of(waif, new WorldWaif(List.of())));
    LambdaMooV17Codec codec = new LambdaMooV17Codec();
    Path dump = temporaryDirectory.resolve("invalidated-waif.db");
    codec.writeAtomic(dump, world, List.of(), List.of());
    assertEquals(true, java.nio.file.Files.readString(dump).contains(raw.replace("c 6853", "c 0")));
    WorldSnapshot restored = codec.read(dump).world().snapshot();
    WaifValue identity = assertInstanceOf(WaifValue.class,
        Objects.requireNonNull(restored.objects().get(1L)).properties().getFirst().value());
    assertEquals(waif.classObject(), identity.classObject());
    assertEquals(waif.owner(), identity.owner());
    assertEquals(List.of(), Objects.requireNonNull(restored.waifs().get(identity)).properties());
  }

  @Test
  void restoresBooleanAndIdentityMapKeysAcrossV17Read(@TempDir Path temporaryDirectory)
      throws IOException {
    WaifValue firstWaif = new WaifValue(new ObjectValue(0), new ObjectValue(0));
    WaifValue secondWaif = new WaifValue(new ObjectValue(0), new ObjectValue(0));
    AnonymousObjectValue firstAnonymous = new AnonymousObjectValue();
    AnonymousObjectValue secondAnonymous = new AnonymousObjectValue();

    MapValue booleanForward =
        new MapValue(Map.of())
            .with(BooleanValue.FALSE, string("false"))
            .with(BooleanValue.TRUE, string("true"));
    MapValue booleanReverse =
        new MapValue(Map.of())
            .with(BooleanValue.TRUE, string("true"))
            .with(BooleanValue.FALSE, string("false"));
    MapValue waifForward =
        new MapValue(Map.of())
            .with(firstWaif, string("first"))
            .with(secondWaif, string("second"));
    MapValue waifReverse =
        new MapValue(Map.of())
            .with(secondWaif, string("second"))
            .with(firstWaif, string("first"));
    MapValue anonymousForward =
        new MapValue(Map.of())
            .with(firstAnonymous, string("first"))
            .with(secondAnonymous, string("second"));
    MapValue anonymousReverse =
        new MapValue(Map.of())
            .with(secondAnonymous, string("second"))
            .with(firstAnonymous, string("first"));

    assertEquals(
        List.of(BooleanValue.FALSE, BooleanValue.TRUE),
        List.copyOf(booleanForward.entries().keySet()));
    assertEquals(
        List.of(BooleanValue.FALSE, BooleanValue.TRUE),
        List.copyOf(booleanReverse.entries().keySet()));
    assertEquals(List.of(firstWaif, secondWaif), List.copyOf(waifForward.entries().keySet()));
    assertEquals(List.of(firstWaif, secondWaif), List.copyOf(waifReverse.entries().keySet()));
    assertEquals(
        List.of(firstAnonymous, secondAnonymous),
        List.copyOf(anonymousForward.entries().keySet()));
    assertEquals(
        List.of(firstAnonymous, secondAnonymous),
        List.copyOf(anonymousReverse.entries().keySet()));

    ListValue state =
        new ListValue(
            List.of(
                firstWaif,
                secondWaif,
                firstAnonymous,
                secondAnonymous,
                booleanForward,
                booleanReverse,
                waifForward,
                waifReverse,
                anonymousForward,
                anonymousReverse));
    WorldObject root =
        new WorldObject(
            0,
            "root",
            0,
            0,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(property("state", state)));
    Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects = new LinkedHashMap<>();
    anonymousObjects.put(
        firstAnonymous,
        new WorldAnonymousObject(
            "first",
            0,
            0,
            0,
            List.of(),
            List.of(new WorldProperty(
                "state",
                new IntegerValue(0),
                0,
                new PropertyPerms(1),
                true,
                false))));
    anonymousObjects.put(
        secondAnonymous,
        new WorldAnonymousObject(
            "second",
            0,
            0,
            0,
            List.of(),
            List.of(new WorldProperty(
                "state",
                new IntegerValue(0),
                0,
                new PropertyPerms(1),
                true,
                false))));
    WorldSnapshot world =
        new WorldSnapshot(0, List.of(0L), Map.of(0L, root), anonymousObjects);
    LambdaMooV17Codec codec = new LambdaMooV17Codec();
    Path checkpoint = temporaryDirectory.resolve("topology.db");

    codec.writeAtomic(checkpoint, world, List.of(), List.of());
    WorldSnapshot restored = codec.read(checkpoint).world().snapshot();

    ListValue restoredState =
        assertInstanceOf(
            ListValue.class,
            Objects.requireNonNull(restored.objects().get(0L)).properties().getFirst().value());
    WaifValue restoredFirstWaif =
        assertInstanceOf(WaifValue.class, restoredState.elements().get(0));
    WaifValue restoredSecondWaif =
        assertInstanceOf(WaifValue.class, restoredState.elements().get(1));
    AnonymousObjectValue restoredFirstAnonymous =
        assertInstanceOf(AnonymousObjectValue.class, restoredState.elements().get(2));
    AnonymousObjectValue restoredSecondAnonymous =
        assertInstanceOf(AnonymousObjectValue.class, restoredState.elements().get(3));
    MapValue restoredBooleanForward =
        assertInstanceOf(MapValue.class, restoredState.elements().get(4));
    MapValue restoredBooleanReverse =
        assertInstanceOf(MapValue.class, restoredState.elements().get(5));
    MapValue restoredWaifForward =
        assertInstanceOf(MapValue.class, restoredState.elements().get(6));
    MapValue restoredWaifReverse =
        assertInstanceOf(MapValue.class, restoredState.elements().get(7));
    MapValue restoredAnonymousForward =
        assertInstanceOf(MapValue.class, restoredState.elements().get(8));
    MapValue restoredAnonymousReverse =
        assertInstanceOf(MapValue.class, restoredState.elements().get(9));

    assertEquals(
        List.of(BooleanValue.FALSE, BooleanValue.TRUE),
        List.copyOf(restoredBooleanForward.entries().keySet()));
    assertEquals(
        List.of(BooleanValue.FALSE, BooleanValue.TRUE),
        List.copyOf(restoredBooleanReverse.entries().keySet()));
    assertEquals(
        List.of(restoredFirstWaif, restoredSecondWaif),
        List.copyOf(restoredWaifForward.entries().keySet()));
    assertEquals(
        List.of(restoredFirstWaif, restoredSecondWaif),
        List.copyOf(restoredWaifReverse.entries().keySet()));
    assertEquals(
        List.of(restoredFirstAnonymous, restoredSecondAnonymous),
        List.copyOf(restoredAnonymousForward.entries().keySet()));
    assertEquals(
        List.of(restoredFirstAnonymous, restoredSecondAnonymous),
        List.copyOf(restoredAnonymousReverse.entries().keySet()));
    assertEquals(booleanForward.toLiteral(), restoredBooleanForward.toLiteral());
    assertEquals(booleanReverse.toLiteral(), restoredBooleanReverse.toLiteral());
    assertEquals(waifForward.toLiteral(), restoredWaifForward.toLiteral());
    assertEquals(waifReverse.toLiteral(), restoredWaifReverse.toLiteral());
    assertEquals(anonymousForward.toLiteral(), restoredAnonymousForward.toLiteral());
    assertEquals(anonymousReverse.toLiteral(), restoredAnonymousReverse.toLiteral());
  }

  private static WorldTxn world() {
    Map<MooValue, MooValue> map = new LinkedHashMap<>();
    map.put(string("key"), new IntegerValue(37));
    WorldObject object =
        new WorldObject(
            0,
            "Latin-1 \u00ff object",
            7,
            0,
            -1,
            -1,
            List.of(),
            List.of(1L),
            List.of(new WorldVerb(
                "evaluate",
                0,
                new VerbPerms(13),
                ArgSpec.THIS,
                -1,
                ArgSpec.THIS,
                "return \"caf\u00e9\";\n")),
            List.of(
                property("integer", new IntegerValue(Long.MIN_VALUE)),
                property("float", new FloatValue(-17.25)),
                property("string", StringValue.of(new byte[] {(byte) 0xff, 0x41})),
                property("object", new ObjectValue(0)),
                property("error", ErrorValue.E_PERM),
                property(
                    "list", new ListValue(List.of(new IntegerValue(1), string("two")))),
                property("map", new MapValue(map))));
    WorldObject child =
        new WorldObject(
            1,
            "child",
            0,
            0,
            -1,
            0,
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WorldProperty(
                    "local",
                    new ListValue(List.of(BooleanValue.TRUE, BooleanValue.FALSE)),
                    0,
                    new PropertyPerms(1),
                    false,
                    true),
                new WorldProperty(
                    "integer",
                    new IntegerValue(Long.MIN_VALUE),
                    0,
                    new PropertyPerms(1),
                    true,
                    false),
                new WorldProperty(
                    "float",
                    new FloatValue(3.5),
                    0,
                    new PropertyPerms(1),
                    false,
                    false),
                new WorldProperty(
                    "string",
                    StringValue.of(new byte[] {(byte) 0xff, 0x41}),
                    0,
                    new PropertyPerms(1),
                    true,
                    false),
                new WorldProperty(
                    "object",
                    new ObjectValue(0),
                    0,
                    new PropertyPerms(1),
                    true,
                    false),
                new WorldProperty("error", ErrorValue.E_PERM, 0, new PropertyPerms(1), true, false),
                new WorldProperty(
                    "list",
                    new ListValue(List.of(new IntegerValue(1), string("two"))),
                    0,
                    new PropertyPerms(1),
                    true,
                    false),
                new WorldProperty("map", new MapValue(map), 0, new PropertyPerms(1), true, false)));
    return new WorldTxn(List.of(0L), List.of(object, child));
  }

  private static WorldProperty property(String name, MooValue value) {
    return new WorldProperty(name, value, 0, new PropertyPerms(1), false, true);
  }

  private static StringValue string(String value) {
    return StringValue.of(value);
  }
}
