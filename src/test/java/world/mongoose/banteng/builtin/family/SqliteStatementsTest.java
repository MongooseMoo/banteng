package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

final class SqliteStatementsTest {
  @Test
  void splitsAtTopLevelSemicolonsLikeSqlite3Complete() {
    assertEquals(List.of("SELECT 1;", " SELECT 2"), SqliteStatements.split("SELECT 1; SELECT 2"));
    assertEquals(
        List.of("SELECT ';', \";\", [;], `;`;", " SELECT 2;"),
        SqliteStatements.split("SELECT ';', \";\", [;], `;`; SELECT 2;"));
    assertEquals(
        List.of("SELECT 1 /* ; */ + 1;", " -- ; \nSELECT 2;"),
        SqliteStatements.split("SELECT 1 /* ; */ + 1; -- ; \nSELECT 2;"));
  }

  @Test
  void keepsTriggerBodiesUntilSemicolonEndSemicolon() {
    String trigger =
        "CREATE TEMP TRIGGER t AFTER INSERT ON a BEGIN INSERT INTO b VALUES (1); END;";
    assertEquals(List.of(trigger, " SELECT 1;"), SqliteStatements.split(trigger + " SELECT 1;"));
  }

  @Test
  void stopsAtNulAndKeepsSeparatorOnlyPieces() {
    assertEquals(List.of(" ;", " "), SqliteStatements.split(" ; "));
    assertEquals(List.of("SELECT 1;"), SqliteStatements.split("SELECT 1;\0SELECT 2;"));
    assertEquals(List.of(), SqliteStatements.split(""));
  }
}
