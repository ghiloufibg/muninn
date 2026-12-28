package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.ClientCommand.ClientType;
import io.github.ghiloufibg.muninn.protocol.command.ClientCommand.ReplyMode;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;

final class ClientSyntax {

  // Keeps the deadline within the range of nanosecond clocks.
  private static final long MAX_PAUSE_MILLIS = Duration.ofDays(365).toMillis();

  private ClientSyntax() {}

  static void define(final CommandTable table) {
    table.define("CLIENT", 1, UNLIMITED, ClientSyntax::parse);
  }

  private static Command parse(final List<Bytes> args) {
    final String action = Arguments.keyword(args.getFirst());
    final List<Bytes> rest = args.subList(1, args.size());
    return switch (action) {
      case "ID" -> {
        requireArguments(action, rest, 0, 0);
        yield new ClientCommand.Id();
      }
      case "GETNAME" -> {
        requireArguments(action, rest, 0, 0);
        yield new ClientCommand.GetName();
      }
      case "SETNAME" -> {
        requireArguments(action, rest, 1, 1);
        yield new ClientCommand.SetName(plainText(rest.getFirst(), "Client names"));
      }
      case "SETINFO" -> {
        requireArguments(action, rest, 2, 2);
        yield setInfo(rest);
      }
      case "INFO" -> {
        requireArguments(action, rest, 0, 0);
        yield new ClientCommand.Info();
      }
      case "LIST" -> list(rest);
      case "KILL" -> {
        requireArguments(action, rest, 1, UNLIMITED);
        yield kill(rest);
      }
      case "PAUSE" -> {
        requireArguments(action, rest, 1, 2);
        yield pause(rest);
      }
      case "UNPAUSE" -> {
        requireArguments(action, rest, 0, 0);
        yield new ClientCommand.Unpause();
      }
      case "REPLY" -> {
        requireArguments(action, rest, 1, 1);
        yield new ClientCommand.Reply(
            switch (Arguments.keyword(rest.getFirst())) {
              case "ON" -> ReplyMode.ON;
              case "OFF" -> ReplyMode.OFF;
              case "SKIP" -> ReplyMode.SKIP_NEXT;
              default -> throw Arguments.syntaxError();
            });
      }
      case "UNBLOCK" -> {
        requireArguments(action, rest, 1, 2);
        yield new ClientCommand.Unblock(
            Arguments.integer(rest.getFirst()), rest.size() == 2 && isError(rest.get(1)));
      }
      case "NO-EVICT" -> {
        requireArguments(action, rest, 1, 1);
        yield new ClientCommand.ProtectFromEviction(isOn(rest.getFirst()));
      }
      case "NO-TOUCH" -> {
        requireArguments(action, rest, 1, 1);
        yield new ClientCommand.ReadUnnoticed(isOn(rest.getFirst()));
      }
      default ->
          throw new MuninnCommandException(
              "unknown subcommand '" + args.getFirst() + "'. Try CLIENT HELP.");
    };
  }

  private static void requireArguments(
      final String action, final List<Bytes> arguments, final int minimum, final int maximum) {
    if (arguments.size() < minimum || arguments.size() > maximum) {
      throw Arguments.wrongArity("client|" + action);
    }
  }

  private static Command setInfo(final List<Bytes> args) {
    return switch (Arguments.keyword(args.getFirst())) {
      case "LIB-NAME" ->
          new ClientCommand.SetLibraryName(plainText(args.get(1), args.getFirst().toString()));
      case "LIB-VER" ->
          new ClientCommand.SetLibraryVersion(plainText(args.get(1), args.getFirst().toString()));
      default -> throw new MuninnCommandException("Unrecognized option '" + args.getFirst() + "'");
    };
  }

  /** Descriptions of clients would not be readable otherwise. */
  static Bytes plainText(final Bytes text, final String description) {
    for (int i = 0; i < text.length(); i++) {
      if (text.byteAt(i) <= ' ' || text.byteAt(i) > '~') {
        throw new MuninnCommandException(
            description + " cannot contain spaces, newlines or special characters.");
      }
    }
    return text;
  }

  private static Command list(final List<Bytes> args) {
    if (args.isEmpty()) {
      return new ClientCommand.ListClients(Optional.empty(), Optional.empty());
    }
    final String option = Arguments.keyword(args.getFirst());
    if (option.equals("TYPE") && args.size() == 2) {
      return new ClientCommand.ListClients(Optional.of(type(args.get(1))), Optional.empty());
    }
    if (option.equals("ID") && args.size() >= 2) {
      final Set<Long> ids =
          args.stream()
              .skip(1)
              .map(
                  id ->
                      Numbers.parseLong(id)
                          .orElseThrow(() -> new MuninnCommandException("Invalid client ID")))
              .collect(Collectors.toUnmodifiableSet());
      return new ClientCommand.ListClients(Optional.empty(), Optional.of(ids));
    }
    throw Arguments.syntaxError();
  }

  private static ClientType type(final Bytes argument) {
    return switch (argument.toString().toLowerCase(Locale.ROOT)) {
      case "normal" -> ClientType.NORMAL;
      case "master" -> ClientType.PRIMARY;
      case "replica", "slave" -> ClientType.REPLICA;
      case "pubsub" -> ClientType.SUBSCRIBER;
      default -> throw new MuninnCommandException("Unknown client type '" + argument + "'");
    };
  }

  private static Command kill(final List<Bytes> args) {
    if (args.size() == 1) {
      return new ClientCommand.KillAddress(args.getFirst().toString());
    }
    if (args.size() % 2 != 0) {
      throw Arguments.syntaxError();
    }
    OptionalLong id = OptionalLong.empty();
    Optional<String> address = Optional.empty();
    Optional<String> localAddress = Optional.empty();
    Optional<ClientType> type = Optional.empty();
    OptionalLong minimumAge = OptionalLong.empty();
    boolean skipSelf = true;
    for (int i = 0; i < args.size(); i += 2) {
      final Bytes value = args.get(i + 1);
      switch (Arguments.keyword(args.get(i))) {
        case "ID" -> {
          final long wanted = Numbers.parseLong(value).orElse(0);
          if (wanted < 1) {
            throw new MuninnCommandException("client-id should be greater than 0");
          }
          id = OptionalLong.of(wanted);
        }
        case "ADDR" -> address = Optional.of(value.toString());
        case "LADDR" -> localAddress = Optional.of(value.toString());
        case "TYPE" -> type = Optional.of(type(value));
        case "MAXAGE" -> minimumAge = OptionalLong.of(minimumAge(value));
        case "SKIPME" ->
            skipSelf =
                switch (Arguments.keyword(value)) {
                  case "YES" -> true;
                  case "NO" -> false;
                  default -> throw Arguments.syntaxError();
                };
        default -> throw Arguments.syntaxError();
      }
    }
    return new ClientCommand.Kill(id, address, localAddress, type, minimumAge, skipSelf);
  }

  private static long minimumAge(final Bytes argument) {
    final long value =
        Numbers.parseLong(argument)
            .orElseThrow(
                () -> new MuninnCommandException("maxage is not an integer or out of range"));
    if (value < 1) {
      throw new MuninnCommandException("maxage should be greater than 0");
    }
    return value;
  }

  private static Command pause(final List<Bytes> args) {
    final boolean onlyWrites =
        args.size() == 2
            && switch (Arguments.keyword(args.get(1))) {
              case "WRITE" -> true;
              case "ALL" -> false;
              default -> throw new MuninnCommandException("CLIENT PAUSE mode must be WRITE or ALL");
            };
    final long millis =
        Numbers.parseLong(args.getFirst())
            .orElseThrow(
                () -> new MuninnCommandException("timeout is not an integer or out of range"));
    if (millis < 0) {
      throw new MuninnCommandException("timeout is negative");
    }
    return new ClientCommand.Pause(
        Duration.ofMillis(Math.min(millis, MAX_PAUSE_MILLIS)), onlyWrites);
  }

  private static boolean isError(final Bytes reason) {
    return switch (Arguments.keyword(reason)) {
      case "ERROR" -> true;
      case "TIMEOUT" -> false;
      default ->
          throw new MuninnCommandException("CLIENT UNBLOCK reason should be TIMEOUT or ERROR");
    };
  }

  private static boolean isOn(final Bytes argument) {
    return switch (Arguments.keyword(argument)) {
      case "ON" -> true;
      case "OFF" -> false;
      default -> throw Arguments.syntaxError();
    };
  }
}
