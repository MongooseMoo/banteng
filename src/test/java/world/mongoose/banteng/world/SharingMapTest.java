package world.mongoose.banteng.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

final class SharingMapTest {
  /** A key whose hash many others share, wholly or in its low bits. */
  private record Key(int id) {
    @Override
    public int hashCode() {
      return id % 3 == 0 ? 7 : id % 3 == 1 ? id << 25 : id;
    }
  }

  @Test
  void everyVersionKeepsWhatAHashMapWould() {
    Random random = new Random(20270101);
    SharingMap<Key, Integer> map = SharingMap.empty();
    Map<Key, Integer> model = new HashMap<>();
    List<SharingMap<Key, Integer>> versions = new ArrayList<>();
    List<Map<Key, Integer>> models = new ArrayList<>();
    for (int step = 0; step < 4000; step++) {
      Key key = new Key(random.nextInt(300));
      if (random.nextInt(3) == 0) {
        map = map.without(key);
        model.remove(key);
      } else {
        map = map.with(key, step);
        model.put(key, step);
      }
      if (step % 200 == 0) {
        versions.add(map);
        models.add(new HashMap<>(model));
      }
    }
    versions.add(map);
    models.add(model);
    for (int version = 0; version < versions.size(); version++) {
      assertEquals(models.get(version).size(), versions.get(version).size());
      for (int id = 0; id < 300; id++) {
        assertEquals(models.get(version).get(new Key(id)), versions.get(version).get(new Key(id)));
      }
    }
  }
}
