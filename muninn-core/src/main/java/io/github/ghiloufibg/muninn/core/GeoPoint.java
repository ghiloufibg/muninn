package io.github.ghiloufibg.muninn.core;

/** A place on earth, in degrees. */
public record GeoPoint(double longitude, double latitude) {

  public static final double MAX_LONGITUDE = 180;

  /** The limit of the Mercator projection, beyond which cells would not be squares. */
  public static final double MAX_LATITUDE = 85.05112878;

  /** How many times each axis is halved, so that a cell number fits into a score exactly. */
  public static final int STEPS = 26;

  private static final double EARTH_RADIUS_METERS = 6_372_797.560856;
  private static final double RADIANS_PER_DEGREE = Math.PI / 180;
  private static final double MAX_TEXT_LATITUDE = 90;
  private static final String TEXT_DIGITS = "0123456789bcdefghjkmnpqrstuvwxyz";
  private static final int TEXT_LENGTH = 11;
  private static final int BITS_PER_DIGIT = 5;

  public boolean isValid() {
    return Math.abs(longitude) <= MAX_LONGITUDE && Math.abs(latitude) <= MAX_LATITUDE;
  }

  /** The number of the cell this is in. Cells that are close mostly have similar numbers. */
  public long toCell() {
    return toCell(MAX_LATITUDE);
  }

  private long toCell(final double maxLatitude) {
    return cell(column(longitude, MAX_LONGITUDE, STEPS), column(latitude, maxLatitude, STEPS));
  }

  /** Which of the equal parts an axis is divided into holds a coordinate. */
  public static long column(final double coordinate, final double max, final int steps) {
    return (long) ((coordinate + max) / (2 * max) * (1L << steps));
  }

  /** Alternates the bits of both columns. */
  public static long cell(final long longitudeColumn, final long latitudeColumn) {
    return spread(longitudeColumn) << 1 | spread(latitudeColumn);
  }

  /** The center of a cell. */
  public static GeoPoint ofCell(final long cell) {
    return new GeoPoint(
        center(collect(cell >>> 1), MAX_LONGITUDE), center(collect(cell), MAX_LATITUDE));
  }

  private static double center(final long column, final double max) {
    final double cells = 1L << STEPS;
    final double low = -max + column / cells * (2 * max);
    final double high = -max + (column + 1) / cells * (2 * max);
    return Math.clamp((low + high) / 2, -max, max);
  }

  private static long spread(final long column) {
    long bits = column;
    bits = (bits | bits << 16) & 0x0000ffff0000ffffL;
    bits = (bits | bits << 8) & 0x00ff00ff00ff00ffL;
    bits = (bits | bits << 4) & 0x0f0f0f0f0f0f0f0fL;
    bits = (bits | bits << 2) & 0x3333333333333333L;
    return (bits | bits << 1) & 0x5555555555555555L;
  }

  private static long collect(final long cell) {
    long bits = cell & 0x5555555555555555L;
    bits = (bits | bits >>> 1) & 0x3333333333333333L;
    bits = (bits | bits >>> 2) & 0x0f0f0f0f0f0f0f0fL;
    bits = (bits | bits >>> 4) & 0x00ff00ff00ff00ffL;
    bits = (bits | bits >>> 8) & 0x0000ffff0000ffffL;
    return (bits | bits >>> 16) & 0x00000000ffffffffL;
  }

  /** The usual text form of a geohash, which covers latitudes up to the poles. */
  public String toGeohash() {
    final long bits = toCell(MAX_TEXT_LATITUDE);
    final StringBuilder text = new StringBuilder(TEXT_LENGTH);
    for (int i = 1; i < TEXT_LENGTH; i++) {
      text.append(TEXT_DIGITS.charAt((int) (bits >>> 2 * STEPS - i * BITS_PER_DIGIT & 0x1f)));
    }
    // Redis has too few bits for the last digit, too, and always makes it a zero.
    return text.append('0').toString();
  }

  /** On a perfect sphere, which is up to half a percent off. */
  public double metersTo(final GeoPoint other) {
    final double v = Math.sin((radians(other.longitude) - radians(longitude)) / 2);
    if (v == 0) {
      return metersNorthTo(other);
    }
    final double u = Math.sin((radians(other.latitude) - radians(latitude)) / 2);
    final double a =
        u * u + Math.cos(radians(latitude)) * Math.cos(radians(other.latitude)) * v * v;
    return 2 * EARTH_RADIUS_METERS * Math.asin(Math.sqrt(a));
  }

  /** The distance between both circles of latitude. */
  public double metersNorthTo(final GeoPoint other) {
    return EARTH_RADIUS_METERS * Math.abs(radians(other.latitude) - radians(latitude));
  }

  /** The angle that a distance spans, seen from the center of the earth. */
  public static double degrees(final double meters) {
    return meters / EARTH_RADIUS_METERS / RADIANS_PER_DEGREE;
  }

  private static double radians(final double degrees) {
    return degrees * RADIANS_PER_DEGREE;
  }
}
