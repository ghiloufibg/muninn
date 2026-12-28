package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.GeoPoint;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand.Center;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand.Details;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand.Limit;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand.Order;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand.Search;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand.Shape;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand.Unit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;

final class GeoSyntax {

  private GeoSyntax() {}

  static void define(final CommandTable table) {
    table.define("GEOADD", 4, UNLIMITED, GeoSyntax::add);
    table.define("GEODIST", 3, UNLIMITED, GeoSyntax::distance);
    table.define(
        "GEOPOS",
        1,
        UNLIMITED,
        args -> new GeoCommand.Positions(args.getFirst(), args.subList(1, args.size())));
    table.define(
        "GEOHASH",
        1,
        UNLIMITED,
        args -> new GeoCommand.Geohashes(args.getFirst(), args.subList(1, args.size())));
    table.define("GEOSEARCH", 6, UNLIMITED, args -> new Parser(args, Variant.SEARCH).parse());
    table.define(
        "GEOSEARCHSTORE", 7, UNLIMITED, args -> new Parser(args, Variant.SEARCH_STORE).parse());
    table.define("GEORADIUS", 5, UNLIMITED, args -> new Parser(args, Variant.RADIUS).parse());
    table.define(
        "GEORADIUS_RO", 5, UNLIMITED, args -> new Parser(args, Variant.RADIUS_READ_ONLY).parse());
    table.define(
        "GEORADIUSBYMEMBER", 4, UNLIMITED, args -> new Parser(args, Variant.MEMBER).parse());
    table.define(
        "GEORADIUSBYMEMBER_RO",
        4,
        UNLIMITED,
        args -> new Parser(args, Variant.MEMBER_READ_ONLY).parse());
  }

  /** Places are ordinary members of a sorted set, scored by their cell. */
  private static Command add(final List<Bytes> args) {
    boolean onlyNew = false;
    boolean onlyExisting = false;
    boolean countChanged = false;
    int next = 1;
    boolean isOption = true;
    while (isOption && next < args.size()) {
      switch (Arguments.keyword(args.get(next))) {
        case "NX" -> onlyNew = true;
        case "XX" -> onlyExisting = true;
        case "CH" -> countChanged = true;
        default -> isOption = false;
      }
      if (isOption) {
        next++;
      }
    }
    if ((args.size() - next) % 3 != 0 || next == args.size() || onlyNew && onlyExisting) {
      throw Arguments.syntaxError();
    }
    final List<SortedSetCommand.MemberScore> entries = new ArrayList<>();
    for (; next < args.size(); next += 3) {
      entries.add(
          new SortedSetCommand.MemberScore(
              args.get(next + 2), point(args.get(next), args.get(next + 1)).toCell()));
    }
    return new SortedSetCommand.Add(
        args.getFirst(),
        new SortedSetCommand.AddOptions(onlyNew, onlyExisting, false, false, countChanged),
        entries);
  }

  private static Command distance(final List<Bytes> args) {
    if (args.size() > 4) {
      throw Arguments.syntaxError();
    }
    return new GeoCommand.Distance(
        args.get(0), args.get(1), args.get(2), args.size() == 4 ? unit(args.get(3)) : Unit.METERS);
  }

  private static GeoPoint point(final Bytes longitude, final Bytes latitude) {
    final GeoPoint point = new GeoPoint(Arguments.score(longitude), Arguments.score(latitude));
    if (!point.isValid()) {
      throw new MuninnCommandException(
          String.format(
              Locale.ROOT,
              "invalid longitude,latitude pair %f,%f",
              point.longitude(),
              point.latitude()));
    }
    return point;
  }

  private static Unit unit(final Bytes argument) {
    return switch (Arguments.keyword(argument)) {
      case "M" -> Unit.METERS;
      case "KM" -> Unit.KILOMETERS;
      case "FT" -> Unit.FEET;
      case "MI" -> Unit.MILES;
      default ->
          throw new MuninnCommandException("unsupported unit provided. please use M, KM, FT, MI");
    };
  }

  private static double length(
      final Bytes argument, final String name, final String mustNotBeNegative) {
    final double value =
        Numbers.parseDouble(argument)
            .orElseThrow(() -> new MuninnCommandException("need numeric " + name));
    if (value < 0) {
      throw new MuninnCommandException(mustNotBeNegative + " cannot be negative");
    }
    return value;
  }

  private enum Variant {
    SEARCH,
    SEARCH_STORE,
    RADIUS,
    RADIUS_READ_ONLY,
    MEMBER,
    MEMBER_READ_ONLY;

    private boolean isSearch() {
      return this == SEARCH || this == SEARCH_STORE;
    }
  }

  /** Reads all the search commands, as they have most options in common. */
  private static final class Parser {
    private final List<Bytes> args;
    private final Variant variant;
    private final Bytes key;
    private int next;
    private Center center;
    private Shape shape;
    private Unit unit;
    private Order order = Order.ANY;
    private OptionalInt count = OptionalInt.empty();
    private boolean any;
    private boolean withDistance;
    private boolean withCell;
    private boolean withPosition;
    private Bytes destination;
    private boolean storeDistance;

    private Parser(final List<Bytes> args, final Variant variant) {
      this.args = args;
      this.variant = variant;
      if (variant == Variant.SEARCH_STORE) {
        destination = args.get(0);
        key = args.get(1);
        next = 2;
      } else {
        key = args.get(0);
        next = 1;
      }
    }

    private Command parse() {
      if (!variant.isSearch()) {
        parsePositional();
      }
      while (next < args.size()) {
        final String option = Arguments.keyword(args.get(next++));
        if (!parseCommon(option)
            && !(variant.isSearch() ? parseSearchOption(option) : parseStore(option))) {
          throw Arguments.syntaxError();
        }
      }
      final Details details = new Details(withDistance, withCell, withPosition);
      if (destination != null && (withDistance || withCell || withPosition)) {
        throw new MuninnCommandException(
            (variant.isSearch() ? "GEOSEARCHSTORE" : "STORE option in GEORADIUS")
                + " is not compatible with WITHDIST, WITHHASH and WITHCOORD options");
      }
      if (center == null) {
        throw new MuninnCommandException(
            "exactly one of FROMMEMBER or FROMLONLAT can be specified for " + name());
      }
      if (shape == null) {
        throw new MuninnCommandException(
            "exactly one of BYRADIUS and BYBOX can be specified for " + name());
      }
      if (any && count.isEmpty()) {
        throw new MuninnCommandException("the ANY argument requires COUNT argument");
      }
      if (count.isPresent() && !any && order == Order.ANY) {
        order = Order.NEAREST_FIRST;
      }
      final Search search =
          new Search(key, center, shape, unit, order, new Limit(count, any), details);
      return destination == null
          ? search
          : new GeoCommand.SearchInto(destination, search, storeDistance, !variant.isSearch());
    }

    private String name() {
      return variant == Variant.SEARCH_STORE ? "GEOSEARCHSTORE" : "GEOSEARCH";
    }

    private void parsePositional() {
      if (variant == Variant.RADIUS || variant == Variant.RADIUS_READ_ONLY) {
        center = new GeoCommand.AtPoint(point(args.get(1), args.get(2)));
        next = 3;
      } else {
        center = new GeoCommand.AtMember(args.get(1));
        next = 2;
      }
      parseCircle();
    }

    private void parseCircle() {
      final double radius = length(args.get(next), "radius", "radius");
      unit = unit(args.get(next + 1));
      shape = new GeoCommand.Circle(radius * unit.toMeters());
      next += 2;
    }

    private boolean parseCommon(final String option) {
      switch (option) {
        case "WITHDIST" -> withDistance = true;
        case "WITHHASH" -> withCell = true;
        case "WITHCOORD" -> withPosition = true;
        case "ASC" -> order = Order.NEAREST_FIRST;
        case "DESC" -> order = Order.FARTHEST_FIRST;
        case "ANY" -> any = true;
        case "COUNT" -> {
          if (next == args.size()) {
            return false;
          }
          final long limit = Arguments.integer(args.get(next++));
          if (limit <= 0) {
            throw new MuninnCommandException("COUNT must be > 0");
          }
          count = OptionalInt.of((int) Math.min(limit, Integer.MAX_VALUE));
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private boolean parseSearchOption(final String option) {
      final int remaining = args.size() - next;
      if (option.equals("FROMMEMBER") && remaining >= 1 && center == null) {
        center = new GeoCommand.AtMember(args.get(next));
        next++;
      } else if (option.equals("FROMLONLAT") && remaining >= 2 && center == null) {
        center = new GeoCommand.AtPoint(point(args.get(next), args.get(next + 1)));
        next += 2;
      } else if (option.equals("BYRADIUS") && remaining >= 2 && shape == null) {
        parseCircle();
      } else if (option.equals("BYBOX") && remaining >= 3 && shape == null) {
        final double width = length(args.get(next), "width", "height or width");
        final double height = length(args.get(next + 1), "height", "height or width");
        unit = unit(args.get(next + 2));
        shape = new GeoCommand.Box(width * unit.toMeters(), height * unit.toMeters());
        next += 3;
      } else if (option.equals("STOREDIST") && variant == Variant.SEARCH_STORE) {
        storeDistance = true;
      } else {
        return false;
      }
      return true;
    }

    private boolean parseStore(final String option) {
      final boolean isStore = option.equals("STORE") || option.equals("STOREDIST");
      if (!isStore
          || next == args.size()
          || variant == Variant.RADIUS_READ_ONLY
          || variant == Variant.MEMBER_READ_ONLY) {
        return false;
      }
      destination = args.get(next++);
      storeDistance = option.equals("STOREDIST");
      return true;
    }
  }
}
