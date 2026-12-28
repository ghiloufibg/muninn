package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.GeoPoint;
import io.github.ghiloufibg.muninn.core.ScoreRange;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand.Order;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand.Search;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RSortedSet;
import io.github.ghiloufibg.muninn.store.ScoredMember;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Function;
import java.util.stream.Stream;

final class GeoCommands {

  /** Makes up for rounding, at about ten centimeters. */
  private static final double MARGIN_DEGREES = 1e-6;

  private record Match(Bytes member, long cell, GeoPoint point, double meters) {}

  private final Keyspace keyspace;

  GeoCommands(final Keyspace keyspace) {
    this.keyspace = keyspace;
  }

  Resp execute(final Db db, final GeoCommand command) {
    return switch (command) {
      case GeoCommand.Distance distance -> distance(db, distance);
      case GeoCommand.Positions positions ->
          forEach(
              db,
              positions.key(),
              positions.members(),
              GeoCommands::positionReply,
              Resp.NullReply.ARRAY);
      case GeoCommand.Geohashes hashes ->
          forEach(
              db,
              hashes.key(),
              hashes.members(),
              point -> Resp.bulk(point.toGeohash()),
              Resp.NullReply.BULK);
      case Search search ->
          new Resp.ArrayReply(
              search(db, search).stream().map(match -> matchReply(match, search)).toList());
      case GeoCommand.SearchInto into -> store(db, into);
    };
  }

  private static Resp distance(final Db db, final GeoCommand.Distance command) {
    final Optional<RSortedSet> set = db.find(command.key(), RSortedSet.class);
    final Optional<GeoPoint> from = set.flatMap(found -> find(found, command.from()));
    final Optional<GeoPoint> to = set.flatMap(found -> find(found, command.to()));
    return from.isEmpty() || to.isEmpty()
        ? Resp.NullReply.BULK
        : distanceReply(from.get().metersTo(to.get()), command.unit());
  }

  private static Resp forEach(
      final Db db,
      final Bytes key,
      final List<Bytes> members,
      final Function<GeoPoint, Resp> reply,
      final Resp missing) {
    final Optional<RSortedSet> set = db.find(key, RSortedSet.class);
    return new Resp.ArrayReply(
        members.stream()
            .map(member -> set.flatMap(found -> find(found, member)).map(reply).orElse(missing))
            .toList());
  }

  private static Optional<GeoPoint> find(final RSortedSet set, final Bytes member) {
    final OptionalDouble score = set.score(member);
    return score.isPresent()
        ? Optional.of(GeoPoint.ofCell((long) score.getAsDouble()))
        : Optional.empty();
  }

  private Resp store(final Db db, final GeoCommand.SearchInto command) {
    final RSortedSet result = new RSortedSet(keyspace.encodingLimits(), keyspace.random());
    for (final Match match : search(db, command.source())) {
      result.put(
          match.member(),
          command.storeDistance()
              ? match.meters() / command.source().unit().toMeters()
              : match.cell());
    }
    db.replace(command.destination(), result);
    return Resp.integer(result.size());
  }

  private static List<Match> search(final Db db, final Search command) {
    final Optional<RSortedSet> set = db.find(command.key(), RSortedSet.class);
    if (set.isEmpty()) {
      return List.of();
    }
    final GeoPoint center =
        switch (command.center()) {
          case GeoCommand.AtPoint at -> at.point();
          case GeoCommand.AtMember at ->
              find(set.get(), at.member())
                  .orElseThrow(
                      () -> new MuninnCommandException("could not decode requested zset member"));
        };
    final Stream<Match> matches =
        cellsAround(center, command.shape()).stream()
            .flatMap(range -> candidates(set.get(), range).stream())
            .map(candidate -> match(candidate, center))
            .filter(match -> isInside(match, center, command.shape()));
    final Stream<Match> chosen =
        command.limit().any() ? matches.limit(command.limit().count().orElseThrow()) : matches;
    final Comparator<Match> nearestFirst = Comparator.comparingDouble(Match::meters);
    final Stream<Match> ordered =
        command.order() == Order.ANY
            ? chosen
            : chosen.sorted(
                command.order() == Order.NEAREST_FIRST ? nearestFirst : nearestFirst.reversed());
    return ordered.limit(command.limit().count().orElse(Integer.MAX_VALUE)).toList();
  }

  private static List<ScoredMember> candidates(final RSortedSet set, final ScoreRange range) {
    final int start = set.rangeStart(range);
    return set.range(start, Math.max(start, set.rangeEnd(range)));
  }

  private static Match match(final ScoredMember candidate, final GeoPoint center) {
    final long cell = (long) candidate.score();
    final GeoPoint point = GeoPoint.ofCell(cell);
    return new Match(candidate.member(), cell, point, center.metersTo(point));
  }

  private static boolean isInside(
      final Match match, final GeoPoint center, final GeoCommand.Shape shape) {
    return switch (shape) {
      case GeoCommand.Circle circle -> match.meters() <= circle.radiusMeters();
      case GeoCommand.Box box -> {
        final GeoPoint point = match.point();
        final GeoPoint sameLatitude = new GeoPoint(center.longitude(), point.latitude());
        yield center.metersNorthTo(point) <= box.heightMeters() / 2
            && point.metersTo(sameLatitude) <= box.widthMeters() / 2;
      }
    };
  }

  /**
   * Divides the map into cells that are at least as large as the area, so that at most two by two
   * of them cover it. Places in the same cell have consecutive scores.
   */
  private static List<ScoreRange> cellsAround(final GeoPoint center, final GeoCommand.Shape shape) {
    final double height = halfHeight(shape) + MARGIN_DEGREES;
    final double width = halfWidth(center, shape) + MARGIN_DEGREES;
    int steps = 0;
    while (steps < GeoPoint.STEPS
        && 2 * GeoPoint.MAX_LONGITUDE / (2L << steps) >= 2 * width
        && 2 * GeoPoint.MAX_LATITUDE / (2L << steps) >= 2 * height) {
      steps++;
    }
    final long columns = 1L << steps;
    final long west = longitudeColumn(center.longitude() - width, columns);
    final long east = longitudeColumn(center.longitude() + width, columns);
    final long south = latitudeColumn(center.latitude() - height, steps);
    final long north = latitudeColumn(center.latitude() + height, steps);
    final int shift = 2 * (GeoPoint.STEPS - steps);
    final List<ScoreRange> ranges = new ArrayList<>();
    for (long row = south; row <= north; row++) {
      // Beyond the 180th meridian the map continues at its other side.
      for (long column = west; column <= Math.min(east, west + columns - 1); column++) {
        final long cell = GeoPoint.cell(Math.floorMod(column, columns), row);
        ranges.add(new ScoreRange(cell << shift, false, cell + 1 << shift, true));
      }
    }
    return ranges;
  }

  /** May lie outside the map. */
  private static long longitudeColumn(final double longitude, final long columns) {
    return (long) Math.floor((longitude + 180) / 360 * columns);
  }

  private static long latitudeColumn(final double latitude, final int steps) {
    final long column = GeoPoint.column(latitude, GeoPoint.MAX_LATITUDE, steps);
    return Math.clamp(column, 0, (1L << steps) - 1);
  }

  private static double halfHeight(final GeoCommand.Shape shape) {
    return GeoPoint.degrees(
        switch (shape) {
          case GeoCommand.Circle circle -> circle.radiusMeters();
          case GeoCommand.Box box -> box.heightMeters() / 2;
        });
  }

  /** Circles of latitude shrink towards the poles, so the same distance spans more degrees. */
  private static double halfWidth(final GeoPoint center, final GeoCommand.Shape shape) {
    final double latitude =
        Math.toRadians(Math.abs(center.latitude()) + halfHeight(shape) + MARGIN_DEGREES);
    if (latitude >= Math.PI / 2) {
      return GeoPoint.MAX_LONGITUDE;
    }
    final double angle =
        Math.toRadians(
            GeoPoint.degrees(
                switch (shape) {
                  case GeoCommand.Circle circle -> circle.radiusMeters();
                  case GeoCommand.Box box -> box.widthMeters() / 2;
                }));
    final double sine = Math.sin(Math.min(angle, Math.PI) / 2) / Math.cos(latitude);
    return sine >= 1 ? GeoPoint.MAX_LONGITUDE : Math.toDegrees(2 * Math.asin(sine));
  }

  private static Resp matchReply(final Match match, final Search command) {
    final GeoCommand.Details details = command.details();
    if (!details.distance() && !details.cell() && !details.position()) {
      return Resp.bulk(match.member());
    }
    final List<Resp> parts = new ArrayList<>(List.of(Resp.bulk(match.member())));
    if (details.distance()) {
      parts.add(distanceReply(match.meters(), command.unit()));
    }
    if (details.cell()) {
      parts.add(Resp.integer(match.cell()));
    }
    if (details.position()) {
      parts.add(positionReply(match.point()));
    }
    return new Resp.ArrayReply(parts);
  }

  private static Resp distanceReply(final double meters, final GeoCommand.Unit unit) {
    return Resp.bulk(String.format(Locale.ROOT, "%.4f", meters / unit.toMeters()));
  }

  private static Resp positionReply(final GeoPoint point) {
    return Resp.array(
        new Resp.DoubleReply(point.longitude()), new Resp.DoubleReply(point.latitude()));
  }
}
