package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class PcreSearchTest {
  @Test
  void aMatchTooDeepForTheStackIsAnErrorOfThePattern() {
    PcreSearch search = new PcreSearch(PcreSearch.compile("(a|b)*c", 0), "ab".repeat(500_000));
    assertEquals("matching depth limit exceeded (-53)",
        assertThrows(PcreSearch.MatchLimitException.class, () -> search.find(0)).getMessage());
  }

  @Test
  void lookingBackSeesTheTextBeforeTheStart() throws PcreSearch.MatchLimitException {
    PcreSearch search = new PcreSearch(PcreSearch.compile("(?<=b)(c)|^(z)", 0), "abcz");
    assertTrue(search.find(2));
    assertEquals(2, search.matcher().start());
    assertEquals("c", search.matcher().group(1));
    assertFalse(search.find(3));
  }
}
