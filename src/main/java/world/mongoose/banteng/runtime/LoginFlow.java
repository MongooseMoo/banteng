package world.mongoose.banteng.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.StringTokenizer;
import java.util.concurrent.TimeUnit;
import world.mongoose.banteng.builtin.family.ConnectionBuiltins;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.vm.MooVm.RootVerbCall;
import world.mongoose.banteng.world.CommandWords;
import world.mongoose.banteng.world.WorldTxn.ResolvedVerb;
import world.mongoose.banteng.vm.VmState;
import world.mongoose.banteng.runtime.MooRuntime.AttemptContext;
import world.mongoose.banteng.runtime.MooRuntime.ConnectionState;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeStep;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeContinuation;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeTransition;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeEffect;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeRequest;
import world.mongoose.banteng.runtime.MooRuntime.LoginTimeoutResult;

/** Login association and its committed unauthenticated timeout monitor. */
final class LoginFlow {
  private final MooRuntime runtime;
  private final PublicationScheduler scheduler;
  private final Optional<ConnectionBuiltins.ListenerControl> listenerControl;

  LoginFlow(MooRuntime runtime, PublicationScheduler scheduler, Optional<ConnectionBuiltins.ListenerControl> listenerControl) {
    this.runtime = runtime;
    this.scheduler = scheduler;
    this.listenerControl = listenerControl;
  }

  RuntimeStep executeLogin(AttemptContext context, long connectionId, String line) {
    ConnectionState connection = runtime.requireConnection(context, connectionId);
    boolean trusted = isTrustedProxy(context, connectionId, connection);
    if (trusted && line.isEmpty()) {
      Optional<ResolvedVerb> blank = context.world.resolveVerb(connection.listenerHandler, "do_blank_command", true);
      if (blank.isEmpty()) {
        return RuntimeStep.returned(List.of());
      }
      return runtime.startStored(context,
          blank.orElseThrow(),
          new RootVerbCall(
              connection.listenerHandler,
            connectionId,
            -1,
            "do_blank_command",
              new ListValue(List.of()),
              line),
          RuntimeContinuation.after(
              RuntimeTransition.LOGIN_BLANK_TRUTH_GATE,
              connectionId,
              line,
              List.of(),
              0,
              0,
              false));
    }
    return executeLoginAuthentication(context, connectionId, line);
  }


  private static boolean isTrustedProxy(
      AttemptContext context, long connectionId, ConnectionState connection) {
    MooValue destinationIp =
        context.connections
            .connectionInfo(connectionId)
            .flatMap(info -> info.get(StringValue.of("destination_ip")))
            .orElse(null);
    return destinationIp instanceof StringValue
        && context.world.serverOption(connection.listenerHandler, "trusted_proxies").orElse(null)
            instanceof ListValue proxies
        && proxies.elements().contains(destinationIp);
  }

  RuntimeStep executeLoginAuthentication(AttemptContext context, long connectionId, String line) {
    ConnectionState connection = runtime.requireConnection(context, connectionId);
    boolean trusted = isTrustedProxy(context, connectionId, connection);
    String loginLine = line;
    if (trusted && line.startsWith("PROXY")) {
      StringTokenizer proxyFields = new StringTokenizer(line, " ");
      if (proxyFields.countTokens() == 6) {
        loginLine = "";
      }
    }
    ResolvedVerb login = context.world.resolveVerb(connection.listenerHandler, "do_login_command", true).orElseThrow();
    List<MooValue> arguments = new ArrayList<>();
    for (String word : CommandWords.split(loginLine)) {
      arguments.add(StringValue.of(word));
    }
    RootVerbCall locals =
        new RootVerbCall(
            connection.listenerHandler,
            connectionId,
            -1,
            "do_login_command",
            new ListValue(arguments),
            loginLine);
    long maximumObjectIdBeforeLogin = context.world.maximumObjectId();
    return runtime.startStored(context,
        login,
        locals,
        RuntimeContinuation.after(
            RuntimeTransition.LOGIN_AUTHENTICATE_AND_ASSOCIATE,
            connectionId,
            loginLine,
            List.of(),
            maximumObjectIdBeforeLogin,
            0,
            false));
  }


  /** Logs the connection in to the player do_login_command returned (server.cc player_connected). */
  RuntimeStep finishLogin(AttemptContext context,
      long connectionId, long maximumObjectIdBeforeLogin, VmState state) {
    List<String> output = state.effects().output();
    ConnectionState connection = context.sessions.get(connectionId);
    // Toast tasks.cc do_login_task: a returned player is associated only while the connection is
    // still connected; boot_player() inside do_login_command leaves nothing to log in.
    if (connection == null
        || context.connections.connectionPlayer(connectionId).orElse(connectionId) >= 0
        || !(state.returnValue().orElse(null) instanceof ObjectValue returned)
        || !context.world.players().contains(returned.value())) {
      return RuntimeStep.returned(output);
    }
    long player = returned.value();
    OptionalLong existingId = context.connections.connectionId(player);
    if (existingId.isEmpty()) {
      boolean created = player > maximumObjectIdBeforeLogin;
      associate(context, connectionId, player);
      return startLoginHook(context, connectionId, connection.listenerHandler, player,
          created ? "user_created" : "user_connected",
          created
              ? deliver(context, connectionId, connection, output, "create_msg", "*** Created ***")
              : deliver(context, connectionId, connection, output,
                  "connect_msg", "*** Connected ***"),
          RuntimeTransition.LOGIN_HOOK_RETURN_OUTPUT);
    }

    long oldConnectionId = existingId.orElseThrow();
    ConnectionState old = runtime.requireConnection(context, oldConnectionId);
    deliver(context, oldConnectionId, old, List.of(),
        "redirect_from_msg", "*** Redirecting connection to new port ***");
    List<String> undelivered = deliver(context, connectionId, connection, output,
        "redirect_to_msg", "*** Redirecting old connection to this port ***");
    if (listenerControl.isPresent()) {
      context.effects.add(RuntimeEffect.boot(oldConnectionId, List.of()));
    }
    runtime.removeSession(context, oldConnectionId);
    if (old.listenerHandler == connection.listenerHandler) {
      associate(context, connectionId, player);
      return startLoginHook(context, connectionId, connection.listenerHandler, player,
          "user_reconnected", undelivered, RuntimeTransition.LOGIN_HOOK_RETURN_OUTPUT);
    }
    // The old listener hears of it while the player counts as disconnected.
    if (context.world.resolveVerb(old.listenerHandler, "user_client_disconnected", true).isEmpty()) {
      return associateRedirectedLogin(context, connectionId, player, undelivered);
    }
    return startLoginHook(context, connectionId, old.listenerHandler, player,
        "user_client_disconnected", undelivered,
        RuntimeTransition.LOGIN_OLD_CLIENT_DISCONNECTED_THEN_ASSOCIATE);
  }

  private void associate(AttemptContext context, long connectionId, long player) {
    if (!runtime.switchConnectionPlayer(context, connectionId, player)) {
      throw new IllegalStateException("stored login switched to a missing player");
    }
  }

  /**
   * Sends a connection its output so far and one server message, ahead of what a hook sends it.
   * Without a listener to send them through, returns them for the caller to pass on.
   */
  private List<String> deliver(AttemptContext context, long connectionId,
      ConnectionState connection, List<String> output, String option, String fallback) {
    List<String> lines = new ArrayList<>(output);
    if (connection.printMessages) {
      lines.addAll(runtime.serverMessage(context, connection.listenerHandler, option, fallback));
    }
    if (listenerControl.isEmpty()) {
      return lines;
    }
    context.effects.add(RuntimeEffect.write(connectionId, lines));
    return List.of();
  }

  RuntimeStep associateRedirectedLogin(AttemptContext context, RuntimeContinuation continuation) {
    return associateRedirectedLogin(
        context, continuation.connectionId(), continuation.first(), continuation.output());
  }

  private RuntimeStep associateRedirectedLogin(
      AttemptContext context, long connectionId, long player, List<String> output) {
    associate(context, connectionId, player);
    return startLoginHook(context, connectionId,
        runtime.requireConnection(context, connectionId).listenerHandler, player,
        "user_connected", output, RuntimeTransition.LOGIN_HOOK_RETURN_OUTPUT);
  }

  private RuntimeStep startLoginHook(AttemptContext context, long connectionId, long listener,
      long player, String verb, List<String> output, RuntimeTransition transition) {
    Optional<ResolvedVerb> hook = context.world.resolveVerb(listener, verb, true);
    if (hook.isEmpty()) {
      return RuntimeStep.returned(output);
    }
    return runtime.startStored(context,
        hook.orElseThrow(),
        new RootVerbCall(
            listener, player, -1, verb, new ListValue(List.of(new ObjectValue(player))), ""),
        RuntimeContinuation.after(transition, connectionId, "", output, player, 0, false));
  }


  void monitorUnauthenticatedConnection(
      long connectionId, ConnectionState openedConnection) {
    while (true) {
      try {
        TimeUnit.MILLISECONDS.sleep(100);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
        return;
      }
      switch (scheduler.submitLoginTimeout(
          RuntimeRequest.timeout(connectionId, openedConnection.generation))) {
        case LoginTimeoutResult.KeepWatching ignored -> { }
        case LoginTimeoutResult.Done ignored -> { return; }
        case LoginTimeoutResult.TimedOut ignored -> { return; }
      }
    }
  }


  LoginTimeoutResult checkLoginTimeoutNow(AttemptContext context, long connectionId, long generation) {
    ConnectionState connection = context.sessions.get(connectionId);
    if (connection == null
        || connection.generation != generation
        || context.connections.connectionPlayer(connectionId).orElse(0) >= 0) {
      return new LoginTimeoutResult.Done();
    }
    MooValue configuredTimeout =
        context.world.serverOption(connection.listenerHandler, "connect_timeout").orElse(null);
    long timeoutSeconds;
    if (configuredTimeout == null) {
      timeoutSeconds = MooRuntime.DEFAULT_CONNECT_TIMEOUT_SECONDS;
    } else if (configuredTimeout instanceof IntegerValue timeout && timeout.value() > 0) {
      timeoutSeconds = timeout.value();
    } else {
      return new LoginTimeoutResult.KeepWatching();
    }
    long idleSeconds =
        runtime.elapsedSeconds(connection.lastActivityNanos);
    if (idleSeconds <= timeoutSeconds) {
      return new LoginTimeoutResult.KeepWatching();
    }
    List<String> lines = new ArrayList<>();
    if (connection.printMessages) {
      lines.addAll(
          runtime.serverMessage(context,
              connection.listenerHandler,
              "timeout_msg",
              "*** Timed-out waiting for login. ***"));
    }
    return new LoginTimeoutResult.TimedOut(lines);
  }


  RuntimeStep executeLoginTimeout(AttemptContext context, long connectionId, long generation) {
    LoginTimeoutResult result = checkLoginTimeoutNow(context, connectionId, generation);
    if (!(result instanceof LoginTimeoutResult.TimedOut timedOut)) {
      return RuntimeStep.loginTimeout(result, List.of());
    }
    List<String> lines = timedOut.lines();
    ConnectionState connection = context.sessions.get(connectionId);
    if (connection == null) {
      throw new IllegalStateException("timed-out connection disappeared within attempt");
    }
    Optional<ResolvedVerb> disconnected =
        context.world.resolveVerb(connection.listenerHandler, "user_disconnected", true);
    if (disconnected.isPresent()) {
      return runtime.startStored(context,
          disconnected.orElseThrow(),
          new RootVerbCall(
              connection.listenerHandler,
              connectionId,
              -1,
              "user_disconnected",
              new ListValue(List.of(new ObjectValue(connectionId))),
              ""),
          RuntimeContinuation.after(
              RuntimeTransition.LOGIN_TIMEOUT_USER_DISCONNECTED_THEN_BOOT,
              connectionId,
              "",
              lines,
              0,
              0,
              false));
    }
    return finishLoginTimeout(context, connectionId, lines);
  }


  RuntimeStep finishLoginTimeout(AttemptContext context, long connectionId, List<String> lines) {
    if (listenerControl.isPresent()) {
      context.effects.add(RuntimeEffect.boot(connectionId, lines));
    }
    runtime.removeSession(context, connectionId);
    return RuntimeStep.loginTimeout(new LoginTimeoutResult.TimedOut(lines), List.of());
  }

}
