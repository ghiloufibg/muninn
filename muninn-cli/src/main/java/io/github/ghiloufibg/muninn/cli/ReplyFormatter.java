package io.github.ghiloufibg.muninn.cli;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.util.List;

/** Renders replies for people, in the style of redis-cli. */
final class ReplyFormatter {

  private ReplyFormatter() {}

  static String format(final Resp reply) {
    return format(reply, 0);
  }

  private static String format(final Resp reply, final int indent) {
    return switch (reply) {
      case Resp.SimpleString text -> text.value();
      case Resp.ErrorReply error -> "(error) " + error.message();
      case Resp.IntegerReply number -> "(integer) " + number.value();
      case Resp.BulkString bulk -> quote(bulk.value());
      case Resp.DoubleReply number -> "(double) " + Numbers.format(number.value());
      case Resp.TextReply text -> text.value().toString();
      case Resp.PairsReply pairs -> formatElements(pairs.elements(), indent);
      case Resp.PushMessage push -> formatElements(push.elements(), indent);
      case Resp.NullReply _ -> "(nil)";
      case Resp.ArrayReply array -> formatElements(array.elements(), indent);
      case Resp.MapReply map -> formatElements(map.keysAndValues(), indent);
      case Resp.KeyedReply keyed -> formatElements(keyed.keysAndValues(), indent);
      case Resp.SetReply set -> formatElements(set.members(), indent);
    };
  }

  private static String formatElements(final List<Resp> elements, final int indent) {
    if (elements.isEmpty()) {
      return "(empty array)";
    }
    final int width = Integer.toString(elements.size()).length();
    final StringBuilder text = new StringBuilder();
    for (int i = 0; i < elements.size(); i++) {
      if (i > 0) {
        text.append('\n').repeat(' ', indent);
      }
      text.append(String.format("%" + width + "d) ", i + 1))
          .append(format(elements.get(i), indent + width + 2));
    }
    return text.toString();
  }

  private static String quote(final Bytes value) {
    final StringBuilder text = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
      final int unsigned = Byte.toUnsignedInt(value.byteAt(i));
      switch (unsigned) {
        case '"', '\\' -> text.append('\\').append((char) unsigned);
        case '\n' -> text.append("\\n");
        case '\r' -> text.append("\\r");
        case '\t' -> text.append("\\t");
        default -> {
          if (unsigned >= ' ' && unsigned <= '~') {
            text.append((char) unsigned);
          } else {
            text.append(String.format("\\x%02x", unsigned));
          }
        }
      }
    }
    return text.append('"').toString();
  }
}
