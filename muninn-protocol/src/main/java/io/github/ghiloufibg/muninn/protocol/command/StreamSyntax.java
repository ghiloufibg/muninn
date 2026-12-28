package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.StreamId;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand.Delivery;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand.RequestedId;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand.Source;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand.Trimming;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand.Waiting;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

final class StreamSyntax {

  private static final long DEFAULT_CLAIMS = 100;
  private static final int CLAIM_FIXED_ARGUMENTS = 4;
  // Keeps the deadline within the range of nanosecond clocks.
  private static final long MAX_WAIT_MILLIS = Duration.ofDays(365).toMillis();

  private static final int DEFAULT_DETAILS = 10;

  private StreamSyntax() {}

  static void define(final CommandTable table) {
    table.define("XADD", 4, UNLIMITED, StreamSyntax::add);
    table.define("XLEN", 1, args -> new StreamCommand.Length(args.get(0)));
    table.define("XRANGE", 3, UNLIMITED, args -> range(args, false));
    table.define("XREVRANGE", 3, UNLIMITED, args -> range(args, true));
    table.define(
        "XDEL",
        2,
        UNLIMITED,
        args -> new StreamCommand.Delete(args.get(0), ids(args.subList(1, args.size()))));
    table.define("XTRIM", 3, UNLIMITED, StreamSyntax::trim);
    table.define("XSETID", 2, UNLIMITED, StreamSyntax::setLastId);
    table.define("XREAD", 3, UNLIMITED, args -> read(args, false));
    table.define("XREADGROUP", 6, UNLIMITED, args -> read(args, true));
    table.define(
        "XACK",
        3,
        UNLIMITED,
        args ->
            new StreamCommand.Acknowledge(
                args.get(0), args.get(1), ids(args.subList(2, args.size()))));
    table.define("XPENDING", 2, UNLIMITED, StreamSyntax::pending);
    table.define("XCLAIM", 5, UNLIMITED, StreamSyntax::claim);
    table.define("XAUTOCLAIM", 5, UNLIMITED, StreamSyntax::claimAutomatically);
    table.define("XGROUP", 1, UNLIMITED, StreamSyntax::group);
    table.define("XINFO", 1, UNLIMITED, StreamSyntax::describe);
    table.define("XGROUPSTATE", 7, UNLIMITED, StreamSyntax::restoreGroup);
  }

  private static Command add(final List<Bytes> args) {
    boolean onlyIfPresent = false;
    int position = 1;
    if (Arguments.keyword(args.get(position)).equals("NOMKSTREAM")) {
      onlyIfPresent = true;
      position++;
    }
    final TrimmingParser trimming = new TrimmingParser(args, position);
    while (trimming.parseNext()) {
      if (trimming.position() < args.size()
          && Arguments.keyword(args.get(trimming.position())).equals("NOMKSTREAM")) {
        onlyIfPresent = true;
        trimming.skip();
      }
    }
    position = trimming.position();
    if (position >= args.size()) {
      throw Arguments.wrongArity("xadd");
    }
    final RequestedId id = requestedId(args.get(position));
    final List<Bytes> fields = args.subList(position + 1, args.size());
    if (fields.isEmpty() || fields.size() % 2 != 0) {
      throw Arguments.wrongArity("xadd");
    }
    if (id.equals(new RequestedId(OptionalLong.of(0), OptionalLong.of(0)))) {
      throw new MuninnCommandException("The ID specified in XADD must be greater than 0-0");
    }
    return new StreamCommand.Add(args.get(0), id, fields, onlyIfPresent, trimming.result());
  }

  private static RequestedId requestedId(final Bytes argument) {
    final String text = argument.toString();
    if (text.equals("*")) {
      return new RequestedId(OptionalLong.empty(), OptionalLong.empty());
    }
    if (text.endsWith("-*")) {
      final StreamId id =
          StreamId.parse(text.substring(0, text.length() - 2) + "-0", 0)
              .orElseThrow(StreamSyntax::invalidId);
      return new RequestedId(OptionalLong.of(id.millis()), OptionalLong.empty());
    }
    final StreamId id = id(argument);
    return new RequestedId(OptionalLong.of(id.millis()), OptionalLong.of(id.sequence()));
  }

  /** Reads options such as {@code MAXLEN ~ 1000 LIMIT 100}, shared by XADD and XTRIM. */
  private static final class TrimmingParser {
    private final List<Bytes> args;
    private int position;
    private String strategy = "";
    private boolean approximate;
    private Optional<StreamId> minId = Optional.empty();
    private long maxLength;
    private OptionalLong limit = OptionalLong.empty();

    private TrimmingParser(final List<Bytes> args, final int position) {
      this.args = args;
      this.position = position;
    }

    private int position() {
      return position;
    }

    private void skip() {
      position++;
    }

    /** Returns false at the first argument that is not about trimming. */
    private boolean parseNext() {
      if (position + 1 >= args.size()) {
        return false;
      }
      final String option = Arguments.keyword(args.get(position));
      switch (option) {
        case "MAXLEN", "MINID" -> parseStrategy(option);
        case "LIMIT" -> {
          limit = OptionalLong.of(notNegative(args.get(position + 1), "LIMIT"));
          position += 2;
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private void parseStrategy(final String option) {
      if (!strategy.isEmpty()) {
        throw new MuninnCommandException(
            strategy.equals(option)
                ? "syntax error, " + option + " specified twice"
                : "syntax error, MAXLEN and MINID options at the same time are not compatible");
      }
      strategy = option;
      position++;
      final String precision = args.get(position).toString();
      if ((precision.equals("~") || precision.equals("=")) && position + 1 < args.size()) {
        approximate = precision.equals("~");
        position++;
      }
      if (option.equals("MAXLEN")) {
        maxLength = notNegative(args.get(position), "MAXLEN");
      } else {
        minId = Optional.of(id(args.get(position)));
      }
      position++;
    }

    private Optional<Trimming> result() {
      if (limit.isPresent() && !approximate) {
        throw new MuninnCommandException(
            "syntax error, LIMIT cannot be used without the special ~ option");
      }
      return strategy.isEmpty()
          ? Optional.empty()
          : Optional.of(new Trimming(minId, maxLength, approximate, limit));
    }
  }

  private static long notNegative(final Bytes argument, final String option) {
    final long value = Arguments.integer(argument);
    if (value < 0) {
      throw new MuninnCommandException("The " + option + " argument must be >= 0.");
    }
    return value;
  }

  private static Command trim(final List<Bytes> args) {
    final TrimmingParser parser = new TrimmingParser(args, 1);
    boolean more = true;
    while (more) {
      more = parser.parseNext();
    }
    if (parser.position() < args.size()) {
      throw Arguments.syntaxError();
    }
    return new StreamCommand.Trim(
        args.get(0),
        parser
            .result()
            .orElseThrow(
                () ->
                    new MuninnCommandException(
                        "syntax error, XTRIM must be called with a trimming strategy")));
  }

  private static Command range(final List<Bytes> args, final boolean reversed) {
    OptionalLong count = OptionalLong.empty();
    for (int i = 3; i < args.size(); i += 2) {
      if (!Arguments.keyword(args.get(i)).equals("COUNT") || i + 1 == args.size()) {
        throw Arguments.syntaxError();
      }
      count = OptionalLong.of(Math.max(0, Arguments.integer(args.get(i + 1))));
    }
    final StreamId from = lowerBound(args.get(reversed ? 2 : 1));
    final StreamId to = upperBound(args.get(reversed ? 1 : 2));
    return new StreamCommand.Range(args.get(0), from, to, reversed, count);
  }

  private static StreamId lowerBound(final Bytes argument) {
    final String text = argument.toString();
    if (text.equals("-")) {
      return StreamId.MIN;
    }
    if (text.equals("+")) {
      return StreamId.MAX;
    }
    return text.startsWith("(")
        ? id(text.substring(1), 0)
            .next()
            .orElseThrow(() -> new MuninnCommandException("invalid start ID for the interval"))
        : id(text, 0);
  }

  private static StreamId upperBound(final Bytes argument) {
    final String text = argument.toString();
    if (text.equals("-")) {
      return StreamId.MIN;
    }
    if (text.equals("+")) {
      return StreamId.MAX;
    }
    return text.startsWith("(")
        ? id(text.substring(1), -1)
            .previous()
            .orElseThrow(() -> new MuninnCommandException("invalid end ID for the interval"))
        : id(text, -1);
  }

  private static Command setLastId(final List<Bytes> args) {
    OptionalLong entriesAdded = OptionalLong.empty();
    Optional<StreamId> maxDeleted = Optional.empty();
    for (int i = 2; i < args.size(); i += 2) {
      if (i + 1 == args.size()) {
        throw Arguments.syntaxError();
      }
      switch (Arguments.keyword(args.get(i))) {
        case "ENTRIESADDED" -> {
          entriesAdded = OptionalLong.of(Arguments.integer(args.get(i + 1)));
          if (entriesAdded.getAsLong() < 0) {
            throw new MuninnCommandException("entries_added must be positive");
          }
        }
        case "MAXDELETEDID" -> maxDeleted = Optional.of(id(args.get(i + 1)));
        default -> throw Arguments.syntaxError();
      }
    }
    final StreamId last = id(args.get(1));
    if (maxDeleted.filter(deleted -> deleted.compareTo(last) > 0).isPresent()) {
      throw new MuninnCommandException(
          "The ID specified in XSETID is smaller than the provided max_deleted_entry_id");
    }
    return new StreamCommand.SetLastId(args.get(0), last, entriesAdded, maxDeleted);
  }

  private static Command read(final List<Bytes> args, final boolean inGroup) {
    OptionalLong count = OptionalLong.empty();
    Optional<Waiting> waiting = Optional.empty();
    Optional<List<Bytes>> member = Optional.empty();
    boolean withoutAcknowledgement = false;
    int position = 0;
    while (position < args.size()) {
      final int remaining = args.size() - position - 1;
      final String option = Arguments.keyword(args.get(position));
      if (option.equals("BLOCK") && remaining >= 1) {
        waiting = Optional.of(waiting(args.get(position + 1)));
        position += 2;
      } else if (option.equals("COUNT") && remaining >= 1) {
        // Like Redis, takes anything below one to mean no limit.
        final long limit = Arguments.integer(args.get(position + 1));
        count = limit < 1 ? OptionalLong.empty() : OptionalLong.of(limit);
        position += 2;
      } else if (option.equals("GROUP") && remaining >= 2) {
        if (!inGroup) {
          throw new MuninnCommandException(
              "The GROUP option is only supported by XREADGROUP. You called XREAD instead.");
        }
        member = Optional.of(args.subList(position + 1, position + 3));
        position += 3;
      } else if (option.equals("NOACK")) {
        if (!inGroup) {
          throw new MuninnCommandException(
              "The NOACK option is only supported by XREADGROUP. You called XREAD instead.");
        }
        withoutAcknowledgement = true;
        position++;
      } else if (option.equals("STREAMS") && remaining >= 1) {
        break;
      } else {
        throw Arguments.syntaxError();
      }
    }
    if (position == args.size()) {
      throw Arguments.syntaxError();
    }
    final List<Bytes> keysAndIds = args.subList(position + 1, args.size());
    if (keysAndIds.size() % 2 != 0) {
      throw new MuninnCommandException(
          "Unbalanced '"
              + (inGroup ? "xreadgroup" : "xread")
              + "' list of streams: for each stream key an ID"
              + (inGroup ? " or '>'" : ", '+', or '$'")
              + " must be specified.");
    }
    if (inGroup && member.isEmpty()) {
      throw new MuninnCommandException("Missing GROUP option for XREADGROUP");
    }
    final List<Source> sources = sources(keysAndIds, inGroup);
    return inGroup
        ? new StreamCommand.ReadGroup(
            member.get().get(0),
            member.get().get(1),
            sources,
            count,
            waiting,
            withoutAcknowledgement)
        : new StreamCommand.Read(sources, count, waiting);
  }

  private static List<Source> sources(final List<Bytes> keysAndIds, final boolean inGroup) {
    final int streams = keysAndIds.size() / 2;
    final List<Source> sources = new ArrayList<>(streams);
    for (int i = 0; i < streams; i++) {
      final Bytes position = keysAndIds.get(streams + i);
      final String text = position.toString();
      if (text.equals("$") && inGroup) {
        throw new MuninnCommandException(
            "The $ ID is meaningless in the context of XREADGROUP: you want to read the history of"
                + " this consumer by specifying a proper ID, or use the > ID to get new messages."
                + " The $ ID would just return an empty result set.");
      }
      if (text.equals(">") && !inGroup) {
        throw new MuninnCommandException(
            "The > ID can be specified only when calling XREADGROUP using the GROUP <group>"
                + " <consumer> option.");
      }
      if (text.equals("+") && inGroup) {
        throw new MuninnCommandException(
            "The + ID is meaningless in the context of XREADGROUP: you want to read the history of"
                + " this consumer by specifying a proper ID, or use the > ID to get new messages."
                + " The + ID would just return an empty result set.");
      }
      if (text.equals("+")) {
        sources.add(new Source(keysAndIds.get(i), Optional.empty(), true));
        continue;
      }
      final boolean onlyNew = text.equals(inGroup ? ">" : "$");
      sources.add(
          new Source(
              keysAndIds.get(i), onlyNew ? Optional.empty() : Optional.of(id(position)), false));
    }
    return sources;
  }

  private static Waiting waiting(final Bytes argument) {
    final long millis =
        Numbers.parseLong(argument)
            .orElseThrow(
                () -> new MuninnCommandException("timeout is not an integer or out of range"));
    if (millis < 0) {
      throw new MuninnCommandException("timeout is negative");
    }
    return new Waiting(
        millis == 0
            ? Optional.empty()
            : Optional.of(Duration.ofMillis(Math.min(millis, MAX_WAIT_MILLIS))));
  }

  private static Command pending(final List<Bytes> args) {
    if (args.size() == 2) {
      return new StreamCommand.PendingSummary(args.get(0), args.get(1));
    }
    int position = 2;
    long minIdle = 0;
    if (Arguments.keyword(args.get(position)).equals("IDLE")) {
      if (args.size() < 4) {
        throw Arguments.syntaxError();
      }
      minIdle = Arguments.integer(args.get(position + 1));
      position += 2;
    }
    final int remaining = args.size() - position;
    if (remaining < 3 || remaining > 4) {
      throw Arguments.syntaxError();
    }
    final long count = Math.max(0, Arguments.integer(args.get(position + 2)));
    return new StreamCommand.PendingDetails(
        args.get(0),
        args.get(1),
        minIdle,
        lowerBound(args.get(position)),
        upperBound(args.get(position + 1)),
        count,
        remaining == 4 ? Optional.of(args.get(position + 3)) : Optional.empty());
  }

  private static long minIdle(final Bytes argument, final String command) {
    return Math.max(
        0,
        Numbers.parseLong(argument)
            .orElseThrow(
                () -> new MuninnCommandException("Invalid min-idle-time argument for " + command)));
  }

  private static Command claim(final List<Bytes> args) {
    final long minIdle = minIdle(args.get(3), "XCLAIM");
    int position = CLAIM_FIXED_ARGUMENTS;
    final List<StreamId> ids = new ArrayList<>();
    while (position < args.size()) {
      final Optional<StreamId> next = StreamId.parse(args.get(position).toString(), 0);
      if (next.isEmpty()) {
        break;
      }
      ids.add(next.get());
      position++;
    }
    OptionalLong idle = OptionalLong.empty();
    OptionalLong deliveredAt = OptionalLong.empty();
    OptionalLong deliveries = OptionalLong.empty();
    boolean force = false;
    boolean onlyIds = false;
    Optional<StreamId> last = Optional.empty();
    while (position < args.size()) {
      final Bytes argument = args.get(position++);
      final String option = Arguments.keyword(argument);
      if (option.equals("FORCE")) {
        force = true;
      } else if (option.equals("JUSTID")) {
        onlyIds = true;
      } else if (position == args.size()) {
        throw unknownClaimOption(argument);
      } else {
        final Bytes value = args.get(position++);
        switch (option) {
          case "IDLE" -> idle = OptionalLong.of(claimNumber(value, "IDLE"));
          case "TIME" -> deliveredAt = OptionalLong.of(claimNumber(value, "TIME"));
          case "RETRYCOUNT" -> deliveries = OptionalLong.of(claimNumber(value, "RETRYCOUNT"));
          case "LASTID" -> last = Optional.of(id(value));
          default -> throw unknownClaimOption(argument);
        }
      }
    }
    return new StreamCommand.Claim(
        args.get(0),
        args.get(1),
        args.get(2),
        minIdle,
        ids,
        idle,
        deliveredAt,
        deliveries,
        force,
        onlyIds,
        last);
  }

  private static long claimNumber(final Bytes argument, final String option) {
    return Numbers.parseLong(argument)
        .orElseThrow(
            () -> new MuninnCommandException("Invalid " + option + " option argument for XCLAIM"));
  }

  private static MuninnCommandException unknownClaimOption(final Bytes option) {
    return new MuninnCommandException("Unrecognized XCLAIM option '" + option + "'");
  }

  private static Command claimAutomatically(final List<Bytes> args) {
    final long minIdle = minIdle(args.get(3), "XAUTOCLAIM");
    long count = DEFAULT_CLAIMS;
    boolean onlyIds = false;
    for (int i = 5; i < args.size(); i++) {
      final String option = Arguments.keyword(args.get(i));
      if (option.equals("COUNT") && i + 1 < args.size()) {
        count = Arguments.integer(args.get(++i));
        if (count < 1 || count > Long.MAX_VALUE / 16) {
          throw new MuninnCommandException("COUNT must be > 0");
        }
      } else if (option.equals("JUSTID")) {
        onlyIds = true;
      } else {
        throw Arguments.syntaxError();
      }
    }
    return new StreamCommand.ClaimAutomatically(
        args.get(0), args.get(1), args.get(2), minIdle, lowerBound(args.get(4)), count, onlyIds);
  }

  private static Command group(final List<Bytes> args) {
    final String action = Arguments.keyword(args.get(0));
    final int count = args.size();
    return switch (action) {
      case "CREATE" -> {
        requireArguments(count >= 4, "xgroup|create");
        boolean createStream = false;
        OptionalLong entriesRead = OptionalLong.empty();
        for (int i = 4; i < count; i++) {
          final String option = Arguments.keyword(args.get(i));
          if (option.equals("MKSTREAM")) {
            createStream = true;
          } else if (option.equals("ENTRIESREAD") && i + 1 < count) {
            entriesRead = entriesRead(args.get(++i));
          } else {
            throw unknownGroupAction(args.get(0));
          }
        }
        yield new StreamCommand.CreateGroup(
            args.get(1), args.get(2), positionOrEnd(args.get(3)), createStream, entriesRead);
      }
      case "SETID" -> {
        requireArguments(count == 4 || count == 6, "xgroup|setid");
        if (count == 6 && !Arguments.keyword(args.get(4)).equals("ENTRIESREAD")) {
          throw unknownGroupAction(args.get(0));
        }
        yield new StreamCommand.MoveGroup(
            args.get(1),
            args.get(2),
            positionOrEnd(args.get(3)),
            count == 6 ? entriesRead(args.get(5)) : OptionalLong.empty());
      }
      case "DESTROY" -> {
        requireArguments(count == 3, "xgroup|destroy");
        yield new StreamCommand.RemoveGroup(args.get(1), args.get(2));
      }
      case "CREATECONSUMER" -> {
        requireArguments(count == 4, "xgroup|createconsumer");
        yield new StreamCommand.CreateConsumer(args.get(1), args.get(2), args.get(3));
      }
      case "DELCONSUMER" -> {
        requireArguments(count == 4, "xgroup|delconsumer");
        yield new StreamCommand.RemoveConsumer(args.get(1), args.get(2), args.get(3));
      }
      default ->
          throw new MuninnCommandException(
              "unknown subcommand '" + args.get(0) + "'. Try XGROUP HELP.");
    };
  }

  private static Command describe(final List<Bytes> args) {
    final int count = args.size();
    return switch (Arguments.keyword(args.get(0))) {
      case "STREAM" -> {
        requireArguments(count >= 2, "xinfo|stream");
        yield count == 2 ? new StreamCommand.DescribeStream(args.get(1)) : describeFully(args);
      }
      case "GROUPS" -> {
        requireArguments(count == 2, "xinfo|groups");
        yield new StreamCommand.DescribeGroups(args.get(1));
      }
      case "CONSUMERS" -> {
        requireArguments(count == 3, "xinfo|consumers");
        yield new StreamCommand.DescribeConsumers(args.get(1), args.get(2));
      }
      default ->
          throw new MuninnCommandException(
              "unknown subcommand '" + args.get(0) + "'. Try XINFO HELP.");
    };
  }

  private static Command describeFully(final List<Bytes> args) {
    final boolean hasCount = args.size() == 5 && Arguments.keyword(args.get(3)).equals("COUNT");
    if (!Arguments.keyword(args.get(2)).equals("FULL") || args.size() != 3 && !hasCount) {
      throw new MuninnCommandException(
          "unknown subcommand or wrong number of arguments for '"
              + args.get(0)
              + "'. Try XINFO HELP.");
    }
    final long count = hasCount ? Arguments.integer(args.get(4)) : DEFAULT_DETAILS;
    if (count < 0) {
      return new StreamCommand.DescribeStreamFully(args.get(1), DEFAULT_DETAILS);
    }
    return new StreamCommand.DescribeStreamFully(
        args.get(1), count == 0 ? Integer.MAX_VALUE : (int) Math.min(count, Integer.MAX_VALUE));
  }

  private static Command restoreGroup(final List<Bytes> args) {
    final List<Bytes> triples = args.subList(7, args.size());
    if (triples.size() % 3 != 0) {
      throw Arguments.syntaxError();
    }
    final List<Delivery> deliveries = new ArrayList<>(triples.size() / 3);
    for (int i = 0; i < triples.size(); i += 3) {
      deliveries.add(
          new Delivery(
              id(triples.get(i)),
              Arguments.integer(triples.get(i + 1)),
              Arguments.integer(triples.get(i + 2))));
    }
    return new StreamCommand.RestoreGroup(
        args.get(0),
        args.get(1),
        id(args.get(2)),
        Arguments.integer(args.get(3)),
        args.get(4),
        Arguments.integer(args.get(5)),
        Arguments.integer(args.get(6)),
        deliveries);
  }

  private static void requireArguments(final boolean satisfied, final String command) {
    if (!satisfied) {
      throw Arguments.wrongArity(command);
    }
  }

  private static MuninnCommandException unknownGroupAction(final Bytes action) {
    return new MuninnCommandException(
        "unknown subcommand or wrong number of arguments for '" + action + "'. Try XGROUP HELP.");
  }

  private static OptionalLong entriesRead(final Bytes argument) {
    final long value = Arguments.integer(argument);
    if (value < -1) {
      throw new MuninnCommandException("value for ENTRIESREAD must be positive or -1");
    }
    return value < 0 ? OptionalLong.empty() : OptionalLong.of(value);
  }

  private static Optional<StreamId> positionOrEnd(final Bytes argument) {
    return argument.toString().equals("$") ? Optional.empty() : Optional.of(id(argument));
  }

  private static List<StreamId> ids(final List<Bytes> arguments) {
    return arguments.stream().map(StreamSyntax::id).toList();
  }

  private static StreamId id(final Bytes argument) {
    return id(argument.toString(), 0);
  }

  private static StreamId id(final String text, final long defaultSequence) {
    return StreamId.parse(text, defaultSequence).orElseThrow(StreamSyntax::invalidId);
  }

  private static MuninnCommandException invalidId() {
    return new MuninnCommandException("Invalid stream ID specified as stream command argument");
  }
}
