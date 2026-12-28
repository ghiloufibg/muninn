package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.GeoPoint;
import java.util.List;
import java.util.OptionalInt;

/** Commands on places, which are kept in sorted sets by the number of their cell. */
public sealed interface GeoCommand extends Command {

  enum Unit {
    METERS(1),
    KILOMETERS(1_000),
    FEET(0.3048),
    MILES(1_609.34);

    private final double meters;

    Unit(final double meters) {
      this.meters = meters;
    }

    public double toMeters() {
      return meters;
    }
  }

  record Distance(Bytes key, Bytes from, Bytes to, Unit unit) implements GeoCommand {}

  record Positions(Bytes key, List<Bytes> members) implements GeoCommand {}

  record Geohashes(Bytes key, List<Bytes> members) implements GeoCommand {}

  sealed interface Center {}

  record AtMember(Bytes member) implements Center {}

  record AtPoint(GeoPoint point) implements Center {}

  sealed interface Shape {}

  record Circle(double radiusMeters) implements Shape {}

  record Box(double widthMeters, double heightMeters) implements Shape {}

  enum Order {
    ANY,
    NEAREST_FIRST,
    FARTHEST_FIRST
  }

  /**
   * How many members to return.
   *
   * @param any whether any will do, rather than the first in order
   */
  record Limit(OptionalInt count, boolean any) {}

  record Details(boolean distance, boolean cell, boolean position) {}

  record Search(
      Bytes key, Center center, Shape shape, Unit unit, Order order, Limit limit, Details details)
      implements GeoCommand {}

  /** Stores members with their distance, or otherwise with their cell so that they stay places. */
  record SearchInto(Bytes destination, Search source, boolean storeDistance, boolean isLegacy)
      implements GeoCommand, GrowsMemory {}
}
