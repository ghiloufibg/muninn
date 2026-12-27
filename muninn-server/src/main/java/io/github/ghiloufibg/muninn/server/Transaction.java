package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.server.CommandEngine.Request;
import java.util.ArrayList;
import java.util.List;

/** Requests queued by one client since MULTI. */
final class Transaction {

  private final List<Request> requests = new ArrayList<>();
  private boolean broken;

  void queue(final Request request) {
    requests.add(request);
  }

  List<Request> requests() {
    return requests;
  }

  /** A request that could not be queued dooms the whole transaction. */
  void markBroken() {
    broken = true;
  }

  boolean isBroken() {
    return broken;
  }
}
