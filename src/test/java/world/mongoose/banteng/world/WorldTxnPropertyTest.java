package world.mongoose.banteng.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import world.mongoose.banteng.value.MooValue.StringValue;
import org.junit.jupiter.api.Test;

final class WorldTxnPropertyTest {
  @Test
  void readsAfterWritesSeeTheNewestValues() {
    Random random = new Random(11);
    WorldTxn txn = root(140).begin();
    String[] names = new String[140];
    for (int id = 0; id < names.length; id++) names[id] = "object-" + id;
    for (int step = 0; step < 4000; step++) {
      // Numbers 64 apart share a place among the objects read lately.
      int id = random.nextInt(4) + 64 * random.nextInt(3);
      id = Math.min(id, names.length - 1);
      if (random.nextInt(3) == 0) {
        names[id] = "step-" + step;
        txn.writeObjectProperty(id, "name", string(names[id]));
      }
      int other = Math.min(random.nextInt(4) + 64 * random.nextInt(3), names.length - 1);
      assertEquals(names[other], txn.object(other).orElseThrow().name());
    }
  }

  @Test
  void whatIsReadAfterAWriteStillConflicts() {
    WorldTxn root = root(8);
    WorldTxn reader = root.begin();
    WorldTxn writer = root.begin();
    assertTrue(reader.object(1).isPresent());
    reader.writeObjectProperty(1, "name", string("mine"));
    assertEquals("object-5", reader.object(5).orElseThrow().name());
    writer.writeObjectProperty(5, "name", string("theirs"));
    assertTrue(writer.commit().isCommitted());
    assertEquals(WorldTxn.Status.CONFLICT, reader.commit().status());
  }

  @Test
  void allOverlappingWritesConflictWithoutPartialPublication() {
    for (int first = 0; first < 8; first++) {
      for (int second = 0; second < 8; second++) {
        writePairPublishesAtomically(new WritePair(first, second));
      }
    }
  }

  private static void writePairPublishesAtomically(WritePair pair) {
    WorldTxn root = root(8);
    WorldTxn first = root.begin();
    WorldTxn second = root.begin();

    StringValue firstName = string("first-" + pair.first());
    StringValue secondName = string("second-" + pair.second());
    WorldResult.Ok<?> firstWrite =
        assertInstanceOf(
            WorldResult.Ok.class,
            first.writeObjectProperty(pair.first(), "name", firstName));
    WorldResult.Ok<?> secondWrite =
        assertInstanceOf(
            WorldResult.Ok.class,
            second.writeObjectProperty(pair.second(), "name", secondName));
    assertEquals(firstName, firstWrite.value());
    assertEquals(secondName, secondWrite.value());
    assertTrue(first.commit().isCommitted());
    WorldTxn.CommitResult secondResult = second.commit();

    if (pair.first() == pair.second()) {
      assertEquals(WorldTxn.Status.CONFLICT, secondResult.status());
      assertEquals(
          "first-" + pair.first(), snapshotObject(root.snapshot(), pair.first()).name());
    } else {
      assertTrue(secondResult.isCommitted());
      assertEquals(
          "first-" + pair.first(), snapshotObject(root.snapshot(), pair.first()).name());
      assertEquals(
          "second-" + pair.second(), snapshotObject(root.snapshot(), pair.second()).name());
    }
    for (long objectId = 0; objectId < 8; objectId++) {
      if (objectId != pair.first() && objectId != pair.second()) {
        assertEquals("object-" + objectId, snapshotObject(root.snapshot(), objectId).name());
      }
    }
  }

  private static WorldTxn root(int objectCount) {
    List<WorldObject> objects = new ArrayList<>();
    for (long objectId = 0; objectId < objectCount; objectId++) {
      objects.add(
          new WorldObject(
              objectId,
              "object-" + objectId,
              0,
              objectId,
              -1,
              -1,
              List.of(),
              List.of(),
              List.of(),
              List.of()));
    }
    return new WorldTxn(List.of(), objects);
  }

  private static StringValue string(String value) {
    return StringValue.of(value);
  }

  private static WorldObject snapshotObject(WorldSnapshot snapshot, long objectId) {
    return Objects.requireNonNull(snapshot.objects().get(objectId));
  }

  private record WritePair(int first, int second) {}
}
