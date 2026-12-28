package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.GeoPoint;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

class GeoCommandsTest {

  private final EngineHarness.Client client = new EngineHarness().connect();

  private static GeoPoint stored(final GeoPoint point) {
    return GeoPoint.ofCell(point.toCell());
  }

  @Test
  void searches_find_exactly_what_checking_every_place_finds() {
    final Random random = new Random(7);
    final Map<String, GeoPoint> places = new TreeMap<>();
    for (int i = 0; i < 400; i++) {
      // Half of them surround the 180th meridian, where the map continues at its other side.
      final double longitude =
          i % 2 == 0
              ? random.nextDouble(-180, 180)
              : (random.nextDouble(178, 182) + 180) % 360 - 180;
      final GeoPoint place = new GeoPoint(longitude, random.nextDouble(-85, 85));
      places.put("p" + i, stored(place));
      client.run("GEOADD places " + place.longitude() + " " + place.latitude() + " p" + i);
    }
    final List<GeoPoint> centers =
        List.of(
            new GeoPoint(0, 0),
            new GeoPoint(180, 10),
            new GeoPoint(-179.9, -40),
            new GeoPoint(20, 85),
            new GeoPoint(20, -84.9));
    for (final GeoPoint center : centers) {
      for (final double meters : new double[] {1, 1e4, 3e5, 2e6, 9e6, 3e7}) {
        final List<Resp> expected = new ArrayList<>();
        places.forEach(
            (name, place) -> {
              if (center.metersTo(place) <= meters) {
                expected.add(Resp.bulk(name));
              }
            });
        final String search =
            "GEOSEARCH places FROMLONLAT %s %s BYRADIUS %s m"
                .formatted(center.longitude(), center.latitude(), meters);
        assertThat(((Resp.ArrayReply) client.run(search)).elements())
            .as(search)
            .containsExactlyInAnyOrderElementsOf(expected);
        assertThat(((Resp.ArrayReply) client.run(search + " COUNT 3 ANY")).elements())
            .hasSize(Math.min(3, expected.size()));
      }
    }
  }

  /** Some builds of Redis round differently, and find nothing here. */
  @Test
  void a_place_is_within_any_distance_of_itself() {
    client.run("GEOADD places 13.361389 38.115556 palermo 15.087269 37.502669 catania");
    assertThat(client.run("GEOSEARCH places FROMMEMBER palermo BYRADIUS 0 m"))
        .isEqualTo(Resp.array(Resp.bulk("palermo")));
  }

  @Test
  void positions_are_returned_close_to_where_they_were_put() {
    client.run("GEOADD places 13.361389 38.115556 palermo");
    final Resp reply = client.run("GEOPOS places palermo");
    final List<Resp> position =
        ((Resp.ArrayReply) ((Resp.ArrayReply) reply).elements().getFirst()).elements();
    assertThat(((Resp.DoubleReply) position.get(0)).value())
        .isCloseTo(13.361389, Offset.offset(1e-5));
    assertThat(((Resp.DoubleReply) position.get(1)).value())
        .isCloseTo(38.115556, Offset.offset(1e-5));
    assertThat(client.run("GEOSEARCH places FROMMEMBER palermo BYRADIUS 1 m WITHCOORD"))
        .isEqualTo(
            Resp.array(
                Resp.array(Resp.bulk("palermo"), Resp.array(position.get(0), position.get(1)))));
  }
}
