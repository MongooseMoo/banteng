package world.mongoose.banteng.persistence;

import static world.mongoose.banteng.persistence.DbScanner.malformed;
import static world.mongoose.banteng.persistence.DbScanner.readCount;
import static world.mongoose.banteng.persistence.DbScanner.readDouble;
import static world.mongoose.banteng.persistence.DbScanner.readInt;
import static world.mongoose.banteng.persistence.DbScanner.readLong;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.BooleanValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;

/** Shared decoder for database values (Toast db_io.cc dbio_read_var). */
final class ValueTagDecoder {
  /** Reads the values that name things of the whole database: anonymous objects and WAIFs. */
  @FunctionalInterface
  interface ReferenceReader {
    MooValue read(DbScanner input, V17Format.ValueTag tag) throws IOException;
  }

  private ValueTagDecoder() {}

  static MooValue readV5(DbScanner input) throws IOException {
    return readV5(input, readInt(input, "value tag"));
  }

  static MooValue readV5(DbScanner input, int tag) throws IOException {
    return read(input, tag, (reader, reference) -> {
      throw malformed("unsupported v5 value tag " + reference.code());
    });
  }

  /**
   * Reads the value after its tag. The lists and maps around the value being read are kept here
   * and not on the thread's stack, so a value may be nested to any depth.
   */
  static MooValue read(DbScanner input, int firstTag, ReferenceReader references)
      throws IOException {
    Collection open = null;
    int tag = firstTag;
    while (true) {
      V17Format.ValueTag kind = V17Format.ValueTag.fromCode(tag);
      if (kind == V17Format.ValueTag.ITERATOR) {
        // A position in a loop over a map is saved as the value it stood at.
        tag = readInt(input, "value tag");
        continue;
      }
      MooValue value;
      if (kind == V17Format.ValueTag.LIST || kind == V17Format.ValueTag.MAP) {
        boolean map = kind == V17Format.ValueTag.MAP;
        Collection begun = new Collection(open, map, readCount(input, map ? "map count" : "list count"));
        if (!begun.complete()) {
          open = begun;
          tag = readInt(input, "value tag");
          continue;
        }
        value = begun.build();
      } else {
        value = readSingle(input, tag, kind, references);
      }
      while (open != null) {
        open.values.add(value);
        if (!open.complete()) break;
        value = open.build();
        open = open.outer;
      }
      if (open == null) return value;
      tag = readInt(input, "value tag");
    }
  }

  private static MooValue readSingle(
      DbScanner input, int tag, V17Format.@Nullable ValueTag kind, ReferenceReader references)
      throws IOException {
    return switch (kind) {
      case INTEGER -> new IntegerValue(readLong(input, "integer value"));
      case OBJECT -> new ObjectValue(readLong(input, "object value"));
      case STRING -> input.readStringValue();
      case ERROR -> {
        long code = readLong(input, "error value");
        yield ErrorValue.fromCode(code & 0xffff_ffffL)
            .orElseThrow(() -> malformed("unsupported error value " + code));
      }
      case FLOAT -> new FloatValue(readDouble(input, "float value"));
      case BOOLEAN -> BooleanValue.of(readLong(input, "boolean value") != 0);
      case NONE -> MooValue.NoneValue.NONE;
      case ANONYMOUS, WAIF -> references.read(input, kind);
      case null -> {
        input.unknownType(tag);
        yield new IntegerValue(0);
      }
      case CLEAR, CATCH, FINALLY, LIST, MAP, ITERATOR ->
          throw malformed("unsupported value tag " + tag);
    };
  }

  /** A list or map whose values are still being read; a map's keys and values alternate. */
  private static final class Collection {
    private final @Nullable Collection outer;
    private final boolean map;
    private final long size;
    private final List<MooValue> values;

    private Collection(@Nullable Collection outer, boolean map, int count) {
      this.outer = outer;
      this.map = map;
      size = map ? 2L * count : count;
      // The count is only what the file says.
      values = new ArrayList<>((int) Math.min(size, 1 << 16));
    }

    private boolean complete() {
      return values.size() == size;
    }

    private MooValue build() {
      if (!map) return new ListValue(values);
      MapValue.Builder built = new MapValue.Builder();
      for (int index = 0; index < values.size(); index += 2) {
        built.put(values.get(index), values.get(index + 1));
      }
      return built.build();
    }
  }
}
