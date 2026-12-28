package io.github.ghiloufibg.muninn.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

class GeoPointTest {

  private static final GeoPoint PALERMO = new GeoPoint(13.361389, 38.115556);
  private static final GeoPoint CATANIA = new GeoPoint(15.087269, 37.502669);

  @Test
  void cells_are_less_than_a_meter_from_their_points() {
    final Random random = new Random(1);
    for (int i = 0; i < 1_000; i++) {
      final GeoPoint point = new GeoPoint(random.nextDouble(-180, 180), random.nextDouble(-85, 85));
      assertThat(point.metersTo(GeoPoint.ofCell(point.toCell()))).isLessThan(1);
    }
  }

  @Test
  void known_places_have_their_known_geohash_and_distance() {
    assertThat(GeoPoint.ofCell(PALERMO.toCell()).toGeohash()).isEqualTo("sqc8b49rny0");
    assertThat(GeoPoint.ofCell(CATANIA.toCell()).toGeohash()).isEqualTo("sqdtr74hyu0");
    assertThat(PALERMO.metersTo(CATANIA)).isCloseTo(166_274, Offset.offset(1.0));
    assertThat(PALERMO.metersTo(PALERMO)).isZero();
  }

  @Test
  void only_places_on_the_map_are_valid() {
    assertThat(new GeoPoint(180, GeoPoint.MAX_LATITUDE).isValid()).isTrue();
    assertThat(new GeoPoint(180.1, 0).isValid()).isFalse();
    assertThat(new GeoPoint(0, -86).isValid()).isFalse();
    assertThat(new GeoPoint(Double.NaN, 0).isValid()).isFalse();
  }
}
