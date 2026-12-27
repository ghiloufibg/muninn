package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.DataPosition;
import org.junit.jupiter.api.Test;

class ElectionTest {

  private static final int SEEDS = Integer.getInteger("muninn.election.seeds", 40);

  @Test
  void a_new_group_waits_for_every_member_and_keeps_the_only_data() {
    final ElectionSimulation group = new ElectionSimulation(3, 1);
    group.giveData(2);
    group.crash(2);
    group.run(20_000);
    assertThat(group.writablePrimary()).isEmpty();

    group.restart(2);
    group.run(20_000);
    assertThat(group.writablePrimary()).hasValue(2);
  }

  @Test
  void a_new_group_with_data_on_two_members_elects_nobody() {
    final ElectionSimulation group = new ElectionSimulation(3, 1);
    group.giveData(0);
    group.giveData(1);
    group.run(30_000);
    assertThat(group.writablePrimary()).isEmpty();
  }

  @Test
  void a_dead_primary_is_replaced_within_a_few_timeouts() {
    final ElectionSimulation group = started(3);
    final int first = group.writablePrimary().getAsInt();
    group.crash(first);
    group.run(4 * ElectionSimulation.TIMEOUT_MILLIS);
    assertThat(group.writablePrimary()).isPresent();
    assertThat(group.writablePrimary().getAsInt()).isNotEqualTo(first);
  }

  @Test
  void a_primary_cut_off_from_the_majority_stops_writing_before_there_is_another() {
    final ElectionSimulation group = started(3);
    final int first = group.writablePrimary().getAsInt();
    group.isolate(first);
    group.run(ElectionSimulation.TIMEOUT_MILLIS);
    assertThat(group.writablePrimary()).isEmpty();
    group.run(4 * ElectionSimulation.TIMEOUT_MILLIS);
    assertThat(group.writablePrimary().getAsInt()).isNotEqualTo(first);
  }

  @Test
  void a_returning_member_does_not_disturb_a_working_primary() {
    final ElectionSimulation group = started(3);
    final int primary = group.writablePrimary().getAsInt();
    final int other = (primary + 1) % 3;
    group.isolate(other);
    group.run(60_000);
    group.reconnectAll();
    final long term = group.term(primary);
    group.run(20_000);
    assertThat(group.writablePrimary()).hasValue(primary);
    assertThat(group.term(primary)).isEqualTo(term);
  }

  @Test
  void the_member_with_the_most_recent_data_wins() {
    for (int seed = 0; seed < 20; seed++) {
      final ElectionSimulation group = new ElectionSimulation(3, seed);
      group.run(20_000);
      final int primary = group.writablePrimary().getAsInt();
      final int stale = (primary + 1) % 3;
      group.isolate(stale);
      group.run(1_000);
      group.crash(primary);
      group.reconnectAll();
      group.run(20_000);
      assertThat(group.writablePrimary()).hasValue((primary + 2) % 3);
    }
  }

  @Test
  void a_minority_never_elects_anyone() {
    final ElectionSimulation group = started(5);
    group.crash(0);
    group.crash(1);
    group.crash(2);
    group.run(60_000);
    assertThat(group.writablePrimary()).isEmpty();
    group.restart(0);
    group.run(20_000);
    assertThat(group.writablePrimary()).isPresent();
  }

  @Test
  void a_member_that_restarts_quickly_does_not_forget_that_the_primary_is_alive() {
    for (int seed = 0; seed < 20; seed++) {
      final ElectionSimulation group = new ElectionSimulation(3, seed);
      group.run(20_000);
      final int primary = group.writablePrimary().getAsInt();
      final int restarting = (primary + 1) % 3;
      group.stopWriting();
      group.run(100);
      group.disconnect(primary, (primary + 2) % 3);
      for (int i = 0; i < 100; i++) {
        group.run(70);
        group.crash(restarting);
        group.restart(restarting);
      }
      assertThat(group.writablePrimary()).hasValue(primary);
    }
  }

  @Test
  void random_failures_among_three_never_allow_two_primaries_or_lose_confirmed_data() {
    survivesRandomFailures(3);
  }

  @Test
  void random_failures_among_four_never_allow_two_primaries_or_lose_confirmed_data() {
    survivesRandomFailures(4);
  }

  @Test
  void random_failures_among_five_never_allow_two_primaries_or_lose_confirmed_data() {
    survivesRandomFailures(5);
  }

  @Test
  void positions_are_ordered_by_term_then_offset_then_origin() {
    assertThat(new DataPosition(2, DataPosition.EMPTY, false))
        .isGreaterThan(new DataPosition(1, 900, true));
    assertThat(new DataPosition(1, 5, false)).isGreaterThan(new DataPosition(1, 4, true));
    assertThat(new DataPosition(1, DataPosition.UNKNOWN, false))
        .isGreaterThan(new DataPosition(1, DataPosition.EMPTY, true));
    assertThat(new DataPosition(1, 5, true)).isGreaterThan(new DataPosition(1, 5, false));
  }

  /** The simulation itself checks the rules after every step. */
  private static void survivesRandomFailures(final int members) {
    for (int seed = 0; seed < SEEDS; seed++) {
      final ElectionSimulation group = new ElectionSimulation(members, seed);
      group.runWithRandomFailures(300_000);
      group.healAll();
      group.run(60_000);
      assertThat(group.writablePrimary()).as("recovers with seed %d", seed).isPresent();
    }
  }

  private static ElectionSimulation started(final int members) {
    final ElectionSimulation group = new ElectionSimulation(members, 7);
    group.run(20_000);
    assertThat(group.writablePrimary()).isPresent();
    return group;
  }
}
