package de.caritas.cob.userservice.api.helper;

import com.google.common.collect.Lists;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Stream;

/** Limit the size of IN clauses and agency requests. Empty selections do not issue a request. */
public final class BatchLookup {
  private static final int BATCH_SIZE = 200;

  private BatchLookup() {}

  public static <K, V> Stream<V> inBatches(
      Stream<K> keys, Function<List<K>, ? extends Collection<V>> read) {
    var ids = keys.filter(Objects::nonNull).distinct().toList();
    return Lists.partition(ids, BATCH_SIZE).stream().flatMap(batch -> read.apply(batch).stream());
  }
}
