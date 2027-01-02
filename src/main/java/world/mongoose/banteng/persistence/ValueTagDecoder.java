package world.mongoose.banteng.persistence;

import static world.mongoose.banteng.persistence.DbScanner.malformed;
import static world.mongoose.banteng.persistence.DbScanner.readCount;
import static world.mongoose.banteng.persistence.DbScanner.readDouble;
import static world.mongoose.banteng.persistence.DbScanner.readInt;
import static world.mongoose.banteng.persistence.DbScanner.readLong;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;

/** Shared decoder for value tags common to v5 and v17 databases. */
final class ValueTagDecoder {
  @FunctionalInterface
  interface NestedValueDecoder {
    MooValue read(DbScanner input) throws IOException;
  }

  @FunctionalInterface
  interface IndexedNestedValueDecoder {
    MooValue read(DbScanner input, int index) throws IOException;
  }

  private ValueTagDecoder() {}

  static MooValue readV5(DbScanner input) throws IOException {
    return readV5(input, readInt(input, "value tag"));
  }

  static MooValue readV5(DbScanner input, int tag) throws IOException {
    return readCommon(input, tag, (NestedValueDecoder) ValueTagDecoder::readV5)
        .orElseThrow(() -> malformed("unsupported v5 value tag " + tag));
  }

  static Optional<MooValue> readCommon(
      DbScanner input, int tag, NestedValueDecoder nestedValueDecoder) throws IOException {
    return readCommon(input, tag, (nestedInput, index) -> nestedValueDecoder.read(nestedInput));
  }

  static Optional<MooValue> readCommon(
      DbScanner input, int tag, IndexedNestedValueDecoder nestedValueDecoder)
      throws IOException {
    return switch (V17Format.ValueTag.fromCode(tag)) {
      case INTEGER -> Optional.of(new IntegerValue(readLong(input, "integer value")));
      case OBJECT -> Optional.of(new ObjectValue(readLong(input, "object value")));
      case STRING -> Optional.of(input.readStringValue());
      case ERROR -> {
        long code = readLong(input, "error value");
        yield Optional.of(
            ErrorValue.fromCode(code & 0xffff_ffffL)
                .orElseThrow(() -> malformed("unsupported error value " + code)));
      }
      case LIST -> {
        int count = readCount(input, "list count");
        List<MooValue> values = new ArrayList<>(DbScanner.capacity(count));
        for (int index = 0; index < count; index++) {
          values.add(nestedValueDecoder.read(input, index));
        }
        yield Optional.of(new ListValue(values));
      }
      case FLOAT -> Optional.of(new FloatValue(readDouble(input, "float value")));
      case NONE -> Optional.of(MooValue.NoneValue.NONE);
      case null, default -> Optional.empty();
    };
  }
}
