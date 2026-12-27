package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Settings of a group whose members elect their own primary.
 *
 * @param members every server of the group, this one included
 */
public record FailoverConfig(Address self, List<Address> members, Duration timeout, Path ballot) {

  private static final int MINIMUM_MEMBERS = 3;

  public FailoverConfig {
    if (members.size() < MINIMUM_MEMBERS || members.stream().distinct().count() < members.size()) {
      throw new MuninnCommandException(
          "'failover-members' must name at least three different servers");
    }
    if (!members.contains(self)) {
      throw new MuninnCommandException("'failover-self' must be one of 'failover-members'");
    }
    members = List.copyOf(members);
  }

  List<Address> others() {
    return members.stream().filter(member -> !member.equals(self)).toList();
  }

  /** Equal only for members with the same settings, as anything else could elect two primaries. */
  String group() {
    return members.stream()
            .map(Address::toString)
            .sorted(Comparator.naturalOrder())
            .collect(Collectors.joining(","))
        + "/"
        + timeout.toMillis();
  }
}
