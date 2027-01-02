package world.mongoose.banteng.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Callable;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.family.ConnectionBuiltins;
import world.mongoose.banteng.builtin.family.ConnectionBuiltins.ConnectionOption;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;
import world.mongoose.banteng.vm.MooVm.RootVerbCall;
import world.mongoose.banteng.world.WorldTxn.ResolvedVerb;
import world.mongoose.banteng.vm.VmState;
import world.mongoose.banteng.runtime.MooRuntime.AttemptContext;
import world.mongoose.banteng.runtime.MooRuntime.ConnectionState;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeStep;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeContinuation;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeTransition;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeEffect;

/** The builtins that act on connections, their options and their input. */
final class ConnectionIo {
  private final MooRuntime runtime;
  private final PublicationScheduler scheduler;
  private final Optional<ConnectionBuiltins.ListenerControl> listenerControl;
  private final TaskRegistry tasks;

  ConnectionIo(MooRuntime runtime, PublicationScheduler scheduler, TaskRegistry tasks,
      Optional<ConnectionBuiltins.ListenerControl> listenerControl) {
    this.runtime = runtime;
    this.scheduler = scheduler;
    this.tasks = tasks;
    this.listenerControl = listenerControl;
  }

  /** The player whose queue a connection or player names. */
  private static long queuePlayer(AttemptContext context, long target) {
    return context.sessions.containsKey(target)
        ? context.connections.connectionPlayer(target).orElse(target) : target;
  }

  BuiltinResult read(AttemptContext context, BuiltinCall call) {
    OptionalLong player = call.arguments().isEmpty()
        ? tasks.lastInputPlayer(call.taskId())
        : OptionalLong.of(queuePlayer(
            context, ((ObjectValue) call.arguments().getFirst()).value()));
    if (player.isEmpty()) {
      return BuiltinResult.error(ErrorValue.E_PERM);
    }
    if (call.arguments().size() == 2 && call.arguments().get(1).isTruthy()) {
      return tasks.readNow(player.orElseThrow());
    }
    return awaitInput(player.orElseThrow(), Optional.empty());
  }

  /** read_http(mode [, connection]) after Toast's argument and permission checks. */
  BuiltinResult readHttp(AttemptContext context, BuiltinCall call) {
    OptionalLong player = call.arguments().size() == 1
        ? tasks.lastInputPlayer(call.taskId())
        : OptionalLong.of(queuePlayer(
            context, ((ObjectValue) call.arguments().get(1)).value()));
    if (player.isEmpty()) {
      return BuiltinResult.error(ErrorValue.E_PERM);
    }
    boolean request = ((StringValue) call.arguments().getFirst()).text().equalsIgnoreCase("request");
    return awaitInput(player.orElseThrow(), Optional.of(new HttpRead(request)));
  }

  private BuiltinResult awaitInput(long player, Optional<HttpRead> http) {
    return tasks.canRead(player)
        ? BuiltinResult.hostWork(new ReadWait(player, http))
        : BuiltinResult.error(ErrorValue.E_INVARG);
  }

  /** Marks a task as reading {@code player}'s input. Its queue wakes it; nothing calls this. */
  record ReadWait(long player, Optional<HttpRead> http) implements Callable<BuiltinResult> {
    @Override
    public BuiltinResult call() {
      throw new IllegalStateException("a reading task waits on its player's queue");
    }
  }

  void applyConnectionOptionRequests(AttemptContext context, VmState task) {
    for (ConnectionBuiltins.ConnectionOptionRequest request : task.effects().drainConnectionOptionRequests()) {
      applyConnectionOption(context, request.target(), request.option(), request.value());
    }
  }

  BuiltinResult applyConnectionOption(AttemptContext context,
      long target, ConnectionBuiltins.ConnectionOption option, MooValue value) {
    long connectionId = target;
    ConnectionState connection = context.sessions.get(target);
    if (connection == null) {
      for (Map.Entry<Long, ConnectionState> entry : context.sessions.entrySet()) {
        if (context.connections.connectionPlayer(entry.getKey()).orElse(Long.MIN_VALUE) == target) {
          connectionId = entry.getKey();
          connection = entry.getValue();
          break;
        }
      }
    }
    if (connection == null) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    long player = queuePlayer(context, connectionId);
    switch (option) {
      case HOLD_INPUT -> tasks.setHoldInput(player, value.isTruthy());
      case DISABLE_OOB -> tasks.setDisableOutOfBand(player, value.isTruthy());
      case BINARY -> {
        connection.binary = value.isTruthy();
        context.effects.add(RuntimeEffect.binary(connectionId, connection.binary));
      }
      case CLIENT_ECHO -> {
        // network.cc network_set_client_echo: IAC WONT ECHO, or IAC WILL ECHO to stop the echo.
        connection.clientEcho = value.isTruthy();
        context.effects.add(RuntimeEffect.notify(
            connectionId, connection.clientEcho ? "\u00ff\u00fc\u0001" : "\u00ff\u00fb\u0001",
            false, true));
      }
      case KEEP_ALIVE -> {
        connection.keepAlive = connection.keepAlive.with(value);
        context.effects.add(RuntimeEffect.keepAlive(connectionId, connection.keepAlive));
      }
      case INTRINSIC_COMMANDS ->
          context.connections.setIntrinsicCommands(connectionId, (ListValue) value);
      case FLUSH_COMMAND ->
          tasks.setFlushCommand(player, value instanceof StringValue command ? command.text() : "");
    }
    return BuiltinResult.value(new IntegerValue(0));
  }

  BuiltinResult connectionOptions(AttemptContext context,
      List<MooValue> arguments, WorldTxn world, long programmer) {
    long target = ((ObjectValue) arguments.getFirst()).value();
    OptionalLong connectionId = context.connections.connectionId(target);
    if (connectionId.isEmpty()) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    ConnectionState connection = context.sessions.get(connectionId.orElseThrow());
    if (connection == null) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    boolean wizard =
        world.isWizard(programmer);
    if (target != programmer && !wizard) {
      return BuiltinResult.error(ErrorValue.E_PERM);
    }
    long player = queuePlayer(context, connectionId.orElseThrow());
    if (arguments.size() == 2) {
      return ConnectionOption.named(((StringValue) arguments.get(1)).text())
          .map(option -> BuiltinResult.value(optionValue(context, connection, target, player, option)))
          .orElseGet(() -> BuiltinResult.error(ErrorValue.E_INVARG));
    }
    List<MooValue> options = new ArrayList<>();
    for (ConnectionOption option : ConnectionOption.values()) {
      options.add(new ListValue(List.of(StringValue.of(option.mooName()),
          optionValue(context, connection, target, player, option))));
    }
    return BuiltinResult.value(new ListValue(options));
  }

  private MooValue optionValue(AttemptContext context, ConnectionState connection, long target,
      long player, ConnectionOption option) {
    return switch (option) {
      case BINARY -> new IntegerValue(connection.binary ? 1 : 0);
      case FLUSH_COMMAND -> StringValue.of(tasks.flushCommand(player));
      case HOLD_INPUT -> new IntegerValue(tasks.holdInput(player) ? 1 : 0);
      case DISABLE_OOB -> new IntegerValue(tasks.disableOutOfBand(player) ? 1 : 0);
      case INTRINSIC_COMMANDS -> context.connections.intrinsicCommands(target).orElseThrow();
      case CLIENT_ECHO -> new IntegerValue(connection.clientEcho ? 1 : 0);
      case KEEP_ALIVE -> connection.keepAlive.toValue();
    };
  }

  BuiltinResult connectionSeconds(AttemptContext context, BuiltinCall call, boolean connected) {
    long target = ((ObjectValue) call.arguments().getFirst()).value();
    OptionalLong connectionId = context.connections.connectionId(target);
    if (connectionId.isEmpty()) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    ConnectionState connection = context.sessions.get(connectionId.orElseThrow());
    if (connection == null || (connected && connection.connectedNanos.isEmpty())) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    long since =
        connected ? connection.connectedNanos.orElseThrow() : connection.lastActivityNanos;
    return BuiltinResult.value(new IntegerValue(runtime.elapsedSeconds(since)));
  }

  BuiltinResult switchPlayer(AttemptContext context, BuiltinCall call) {
    long oldPlayer = ((ObjectValue) call.arguments().getFirst()).value();
    long newPlayer = ((ObjectValue) call.arguments().get(1)).value();
    long connectionId = context.connections.connectionId(oldPlayer).orElseThrow();
    ConnectionState source = runtime.requireConnection(context, connectionId);
    OptionalLong destinationId = context.connections.connectionId(newPlayer);
    boolean silent = call.arguments().size() == 3 && call.arguments().get(2).isTruthy();
    runtime.switchConnectionPlayer(context, connectionId, newPlayer);
    source.switched = oldPlayer;
    if (destinationId.isPresent()) {
      long redirectedId = destinationId.orElseThrow();
      ConnectionState redirected = runtime.removeSession(context, redirectedId);
      source.switched = newPlayer;
      if (!silent && redirected != null && redirected.printMessages) {
        context.effects.add(RuntimeEffect.write(redirectedId,
            runtime.serverMessage(context, redirected.listenerHandler, "redirect_from_msg",
                "*** Redirecting connection to new port ***")));
      }
      if (!silent && source.printMessages) {
        context.effects.add(RuntimeEffect.write(connectionId,
            runtime.serverMessage(context, source.listenerHandler, "redirect_to_msg",
                "*** Redirecting old connection to this port ***")));
      }
      context.effects.add(RuntimeEffect.boot(redirectedId, List.of()));
    } else if (!silent && source.printMessages) {
      context.effects.add(RuntimeEffect.write(connectionId,
          runtime.serverMessage(context, source.listenerHandler, "connect_msg", "*** Connected ***")));
    }
    return BuiltinResult.value(new IntegerValue(0));
  }

  void publishPlayerSwitches(AttemptContext context) {
    for (Map.Entry<Long, ConnectionState> entry : context.sessions.entrySet()) {
      ConnectionState connection = entry.getValue();
      long oldPlayer = connection.switched;
      if (oldPlayer == 0 || connection.switchNotifying) continue;
      long player = context.connections.connectionPlayer(entry.getKey()).orElse(entry.getKey());
      connection.switchNotifying = true;
      if (oldPlayer != player && context.world.players().contains(oldPlayer)) {
        if (playerSwitchNotifier(context, entry.getKey(), connection.listenerHandler,
            oldPlayer, "user_disconnected", true)) continue;
      }
      afterPlayerSwitchNotifier(context, entry.getKey(), true);
    }
  }

  void afterPlayerSwitchNotifier(AttemptContext context, long connectionId, boolean disconnected) {
    ConnectionState connection = context.sessions.get(connectionId);
    if (connection == null) return;
    long player = context.connections.connectionPlayer(connectionId).orElse(connectionId);
    if (disconnected && context.world.players().contains(player)
        && playerSwitchNotifier(context, connectionId, connection.listenerHandler, player,
            connection.switched == player ? "user_reconnected" : "user_connected", false)) return;
    connection.switched = 0;
    connection.switchNotifying = false;
  }

  private boolean playerSwitchNotifier(AttemptContext context, long connectionId, long listener,
      long player, String verb, boolean disconnected) {
    Optional<ResolvedVerb> resolution = context.world.resolveVerb(listener, verb, true);
    if (resolution.isEmpty()) return false;
    context.spawnedSteps.add(runtime.startStored(context, resolution.orElseThrow(),
            new RootVerbCall(listener, player, -1, verb,
                new ListValue(List.of(new ObjectValue(player))), ""),
            RuntimeContinuation.after(RuntimeTransition.SWITCH_PLAYER_NOTIFIER_RETURN,
                connectionId, "", List.of(), 0, 0, disconnected)));
    return true;
  }

  BuiltinResult outputDelimiters(AttemptContext context,
      List<MooValue> arguments, WorldTxn world, long programmer) {
    long target = ((ObjectValue) arguments.getFirst()).value();
    boolean wizard =
        world.isWizard(programmer);
    if (target != programmer && !wizard) {
      return BuiltinResult.error(ErrorValue.E_PERM);
    }
    OptionalLong connectionId = context.connections.connectionId(target);
    if (connectionId.isEmpty()) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    ConnectionState connection = context.sessions.get(connectionId.orElseThrow());
    if (connection == null) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    return BuiltinResult.value(
        new ListValue(
            List.of(
                StringValue.of(connection.prefix.orElse("")), StringValue.of(connection.suffix.orElse("")))));
  }

  BuiltinResult flushInput(AttemptContext context,
      List<MooValue> arguments, WorldTxn world, long programmer) {
    long target = ((ObjectValue) arguments.getFirst()).value();
    boolean wizard =
        world.isWizard(programmer);
    if (target != programmer && !wizard) {
      return BuiltinResult.error(ErrorValue.E_PERM);
    }

    List<String> report = tasks.flushInput(queuePlayer(context, target))
        .orElse(List.of(">> No pending input to flush..."));
    OptionalLong connectionId = context.connections.connectionId(target);
    if (arguments.size() == 2 && arguments.get(1).isTruthy() && connectionId.isPresent()) {
      context.effects.add(RuntimeEffect.write(connectionId.orElseThrow(), report));
    }
    return BuiltinResult.value(new IntegerValue(0));
  }

  void applyForcedInputRequests(AttemptContext context, VmState task) {
    for (ConnectionBuiltins.ForcedInputRequest request : task.effects().drainForcedInputRequests()) {
      scheduler.forceInput(queuePlayer(context, request.target()),
          context.connections.connectionId(request.target()), request.line(), request.atFront());
    }
  }

  void applyNotificationRequests(AttemptContext context, VmState task, long taskPlayer) {
    for (ConnectionBuiltins.NotificationRequest request : task.effects().drainNotificationRequests()) {
      long notificationPlayer =
          context.connections
              .connectionPlayer(request.connectionId())
              .orElse(request.connectionId());
      boolean ordinaryCurrentPlayerOutput =
          notificationPlayer == taskPlayer && !request.noFlush() && !request.noNewline();
      if (ordinaryCurrentPlayerOutput || listenerControl.isEmpty()) {
        task.effects().stageOutput(request.line());
      } else {
        context.effects
            .add(
                RuntimeEffect.notify(
                    request.connectionId(),
                    request.line(),
                    request.noFlush(),
                    request.noNewline()));
      }
    }
  }

  /** Marks connections to close once the task stops (server.cc boot_player sets disconnect_me). */
  void applyBootPlayerTargets(AttemptContext context, VmState task) {
    for (long target : task.effects().drainBootPlayerTargets()) {
      long connectionId = target;
      ConnectionState connection = context.sessions.get(connectionId);
      if (connection == null) {
        for (Map.Entry<Long, ConnectionState> entry : context.sessions.entrySet()) {
          if (context.connections.connectionPlayer(entry.getKey()).orElse(Long.MIN_VALUE)
              == target) {
            connectionId = entry.getKey();
            connection = entry.getValue();
            break;
          }
        }
      }
      if (connection == null) {
        continue;
      }

      context.connections.markDisconnecting(connectionId);
      context.disconnecting.add(connectionId);
    }
  }

  /** Closes the connections a task booted (server.cc main_loop). */
  void disconnectBooted(AttemptContext context) {
    for (long connectionId : List.copyOf(context.disconnecting)) {
      context.disconnecting.remove(connectionId);
      ConnectionState connection = context.sessions.get(connectionId);
      if (connection == null) {
        continue;
      }
      long disconnectedPlayer = context.connections.connectionPlayer(connectionId).orElse(connectionId);
      long listenerHandler = connection.listenerHandler;
      List<String> lines = new ArrayList<>();
      if (connection.printMessages) {
        lines.addAll(runtime.serverMessage(context, listenerHandler, "boot_msg", "*** Disconnected ***"));
      }
      runtime.removeSession(context, connectionId);
      Optional<ResolvedVerb> disconnected = context.world.resolveVerb(listenerHandler, "user_disconnected", true);
      if (disconnected.isPresent()) {
        // The queue stays connected until the hook first stops (server.cc main_loop).
        context.disconnectingQueues.add(context.closed.removeLast());
        context.spawnedSteps
            .add(
                runtime.startStored(context,
                    disconnected.orElseThrow(),
                    new RootVerbCall(
                        listenerHandler,
                        disconnectedPlayer,
                        -1,
                        "user_disconnected",
                        new ListValue(List.of(new ObjectValue(disconnectedPlayer))),
                        ""),
                    RuntimeContinuation.after(
                        RuntimeTransition.BOOT_PLAYER_USER_DISCONNECTED_THEN_BOOT,
                        connectionId,
                        "",
                        lines,
                        disconnectedPlayer,
                        0,
                        false)));
      } else {
        finishBootPlayer(context, connectionId, lines);
      }
    }
  }

  RuntimeStep finishBootPlayer(AttemptContext context, long connectionId, List<String> lines) {
    if (listenerControl.isPresent()) {
      context.effects.add(RuntimeEffect.boot(connectionId, lines));
    }
    return RuntimeStep.returned(List.of());
  }

  void closeRecycledPlayerConnections(AttemptContext context) {
    for (Map.Entry<Long, ConnectionState> entry : new ArrayList<>(context.sessions.entrySet())) {
      long connectionId = entry.getKey();
      long player = context.connections.connectionPlayer(connectionId).orElse(Long.MIN_VALUE);
      if (player < 0 || context.world.object(player).isPresent()) {
        continue;
      }

      ConnectionState connection = entry.getValue();
      runtime.removeSession(context, connectionId);
      List<String> lines = new ArrayList<>();
      if (connection.printMessages) {
        lines.addAll(
            runtime.serverMessage(context, connection.listenerHandler, "recycle_msg", "*** Recycled ***"));
      }
      if (listenerControl.isPresent()) {
        context.effects.add(RuntimeEffect.boot(connectionId, lines));
      }
    }
  }
}
