package world.mongoose.banteng.vm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.BuiltinHosts;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.world.ArgSpec;
import world.mongoose.banteng.world.PropertyPerms;
import world.mongoose.banteng.world.VerbPerms;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldTxn;
import world.mongoose.banteng.world.WorldVerb;

/** Toast execute.cc: who may use an object's built-in properties, and what pass() goes by. */
final class BuiltInPropertyAndPassTest {
  private static final long WIZARD = 1;
  private static final long PROGRAMMER = 2;

  @Test
  void programmersMaySetOnlyTheirOwnBuiltInProperties() {
    // #3 belongs to the programmer, #1 to the wizard; the programmer #2 is a player.
    assertEquals("{\"x\", 1, 0, \"yes\"}",
        run(PROGRAMMER, "return {#3.name = \"x\", #3.r = 1, #3.w = 0, #3.f = \"yes\"};"));
    assertEquals("{E_PERM, E_PERM, E_PERM, E_PERM, E_PERM}", run(PROGRAMMER,
        "return {`#1.name = \"x\" ! ANY', `#1.r = 1 ! ANY', `#1.w = 1 ! ANY', `#1.f = 1 ! ANY',"
            + " `#1.a = 1 ! ANY'};"));
    assertEquals("{E_PERM, E_PERM, E_PERM, E_PERM}", run(PROGRAMMER,
        "return {`#2.name = \"x\" ! ANY', `#3.owner = #2 ! ANY', `#3.wizard = 1 ! ANY',"
            + " `#3.programmer = 1 ! ANY'};"));
    assertEquals("{E_TYPE, E_TYPE, E_PERM}", run(PROGRAMMER,
        "return {`#1.name = 1 ! ANY', `#1.owner = 1 ! ANY', `#3.contents = {} ! ANY'};"));
    assertEquals("{\"x\", #1, E_PERM}", run(WIZARD,
        "return {#2.name = \"x\", #3.owner = #1, `#3.location = #1 ! ANY'};"));
  }

  @Test
  void protectedBuiltInPropertiesAreForWizards() {
    String source = "return {`#3.name ! ANY', `#3.name = \"x\" ! ANY', #3.owner};";
    assertEquals("{E_PERM, E_PERM, #2}", run(PROGRAMMER, source, "protect_name"));
    assertEquals("{\"thing\", \"x\", #2}", run(WIZARD, source, "protect_name"));
    assertEquals("{\"thing\", \"x\", #2}", run(PROGRAMMER, source));
  }

  @Test
  void anonymousObjectsHaveEveryBuiltInProperty() {
    assertEquals("{#-1, 0, {}, 0, 0, 0, 1}", run(WIZARD,
        "a = create(#3, 1); a.r = 1;"
            + " return {a.location, a.last_move, a.contents, a.wizard, a.w, a.f, a.r};"));
    assertEquals("{E_PERM, E_PERM, E_PERM, E_INVARG}", run(WIZARD,
        "a = create(#3, 1); return {`a.location = #1 ! ANY', `a.last_move = 1 ! ANY',"
            + " `a.contents = {} ! ANY', `a.wizard = 1 ! ANY'};"));
  }

  @Test
  void passGoesByTheCallRatherThanTheVariables() {
    assertEquals("{\"parent\", \"work\", #3}", run(WIZARD, "return #3:work();"));
    assertEquals("{E_VERBNF, \"Verb not found: #3:lonely()\", {#3, \"lonely\"}}",
        run(WIZARD, "return #3:lonely();"));
  }

  private static String run(long programmer, String source, String... options) {
    List<WorldProperty> settings = java.util.Arrays.stream(options)
        .map(name -> property(name, new IntegerValue(1))).toList();
    WorldTxn root = new WorldTxn(List.of(WIZARD, PROGRAMMER), List.of(
        object(0, "system", 0, 1, List.of(), List.of(), List.of(),
            List.of(property("server_options", new ObjectValue(5)))),
        object(1, "wizard", 7, 1, List.of(), List.of(), List.of(), List.of()),
        object(2, "programmer", 3, 2, List.of(), List.of(), List.of(), List.of()),
        object(3, "thing", 256, 2, List.of(4L), List.of(), List.of(
            verb("work", "this = #1; verb = \"other\"; return pass();"),
            verb("lonely", "try return pass(); except e (ANY) return e[1..3]; endtry")), List.of()),
        object(4, "parent", 256, 2, List.of(), List.of(3L),
            List.of(verb("work", "return {\"parent\", verb, this};")), List.of()),
        object(5, "options", 0, 1, List.of(), List.of(), List.of(), settings)));
    try (WorldTxn world = root.begin()) {
      var builtins = new BuiltinCatalog(BuiltinHosts.builder().build());
      builtins.reloadServerOptions(world);
      var program = new MooCompiler().compile(source);
      var state = new VmState(new TaskOrigin(Map.of("player", new ObjectValue(programmer)),
          programmer, new ObjectValue(programmer), "test", "test", true),
          new TaskBudget(60_000, 5, 50));
      var vm = new MooVm();
      vm.execute(program, state, world, builtins, builtins.hosts(), programmer);
      while (state.outcome() == VmState.Outcome.PENDING_BUILTIN) {
        vm.authorizePendingBuiltin(state, world, builtins, builtins.hosts(), programmer);
        vm.execute(program, state, world, builtins, builtins.hosts(), programmer);
      }
      return state.returnValue().orElseThrow().toLiteral();
    }
  }

  private static WorldObject object(long id, String name, int flags, long owner,
      List<Long> parents, List<Long> children, List<WorldVerb> verbs,
      List<WorldProperty> properties) {
    return new WorldObject(
        id, name, flags, owner, -1, parents, List.of(), children, verbs, properties);
  }

  private static WorldProperty property(String name, world.mongoose.banteng.value.MooValue value) {
    return new WorldProperty(name, value, WIZARD, new PropertyPerms(1), false, true);
  }

  private static WorldVerb verb(String name, String source) {
    return new WorldVerb(
        name, WIZARD, new VerbPerms(12), ArgSpec.NONE, -1, ArgSpec.NONE, source);
  }
}
