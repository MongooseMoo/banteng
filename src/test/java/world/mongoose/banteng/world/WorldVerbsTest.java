package world.mongoose.banteng.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import world.mongoose.banteng.value.MooValue.StringValue;

final class WorldVerbsTest {
  @Test
  void indexedNamesMatchTheSameVerbsAsASearchOfEachVerb() {
    Random random = new Random(20270101);
    String[] names = {"look", "l*ook", "LOOK", "get take", "g*et t*ake", "*", "foo*", "foo*bar",
        "a b*c d", "x", "X*", "  spaced  out ", "\u00c9t\u00e9", "foo", "foobar", "@set*prop"};
    String[] words = {"look", "l", "lo", "lox", "get", "g", "ge", "take", "t", "foo", "foob",
        "foobarx", "a", "b", "bc", "d", "x", "xy", "spaced", "out", "\u00e9t\u00e9", "", "@set",
        "@setprop", "a b*c d", "get take", "nothing"};
    for (int round = 0; round < 300; round++) {
      List<WorldVerb> verbs = new ArrayList<>();
      for (int count = random.nextInt(14); count > 0; count--) {
        verbs.add(new WorldVerb(names[random.nextInt(names.length)], 0, new VerbPerms(5),
            ArgSpec.NONE, -1, ArgSpec.NONE, ""));
      }
      WorldVerbs indexed = WorldVerbs.copyOf(verbs);
      for (String word : words) {
        int from = 0;
        for (int position = 0; position < verbs.size(); position++) {
          // A single verb is always searched without the index.
          if (WorldVerbs.copyOf(List.of(verbs.get(position))).find(word, 0) < 0) continue;
          assertEquals(position, indexed.find(word, from), () -> word + " in " + verbs);
          from = position + 1;
        }
        assertEquals(-1, indexed.find(word, from), () -> word + " in " + verbs);
      }
    }
  }

  @Test
  void aVerbsOwnNamesValueFindsItThoughNoSingleWordDoes() {
    List<WorldVerb> verbs = new ArrayList<>();
    for (String names : List.of("one", "two", "three", "four", "five", "six seven*th")) {
      verbs.add(new WorldVerb(names, 0, new VerbPerms(5), ArgSpec.NONE, -1, ArgSpec.NONE, ""));
    }
    assertEquals(5, WorldTxn.definedVerbIndex(verbs, verbs.get(5).namesValue()));
    assertEquals(-1, WorldTxn.definedVerbIndex(verbs, StringValue.of("six seven*th")));
    assertEquals(5, WorldTxn.definedVerbIndex(verbs, StringValue.of("SEVEN")));
  }
}
