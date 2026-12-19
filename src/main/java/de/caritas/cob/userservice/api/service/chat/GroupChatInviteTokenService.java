package de.caritas.cob.userservice.api.service.chat;

import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Retires lazy invite creation in stages. New chats already receive a token on insert. */
@Service
@Slf4j
public class GroupChatInviteTokenService implements ApplicationRunner {

  public enum Mode {
    COMPATIBLE,
    AUDIT,
    BACKFILL,
    READ_ONLY
  }

  private static final int BATCH_SIZE = 200;
  private final NamedParameterJdbcTemplate jdbc;
  private final TransactionTemplate transaction;
  private final Mode mode;
  private final int maxBatches;

  public GroupChatInviteTokenService(
      NamedParameterJdbcTemplate jdbc,
      PlatformTransactionManager transactions,
      @Value("${chat.invite.tokens.mode:COMPATIBLE}") Mode mode,
      @Value("${chat.invite.tokens.max-batches:10}") int maxBatches) {
    this.jdbc = jdbc;
    this.transaction = new TransactionTemplate(transactions);
    this.mode = mode;
    this.maxBatches = maxBatches;
  }

  private record LockedToken(Long chatId, String token) {}

  /** Optional startup maintenance. The default does no additional work on startup. */
  @Override
  public void run(ApplicationArguments arguments) {
    if (mode == Mode.COMPATIBLE) return;
    long before = missingCount();
    log.info("Group invite token audit found {} missing tokens", before);
    if (before == 0 || mode == Mode.AUDIT) return;
    if (mode == Mode.READ_ONLY) {
      throw new IllegalStateException(
          "Backfill missing group invite tokens before enabling read-only lists");
    }
    if (maxBatches < 1)
      throw new IllegalArgumentException("Expected a positive group invite batch count");
    long cursor = Long.MIN_VALUE;
    for (int batch = 0; batch < maxBatches; batch++) {
      // Select keys without locking the scanned range. Recheck under primary-key locks, then
      // commit before starting another batch. Concurrent replicas keep an already issued token.
      var ids =
          jdbc.queryForList(
              "SELECT id FROM chat WHERE id > :after AND invite_token IS NULL ORDER BY id LIMIT :size",
              Map.of("after", cursor, "size", BATCH_SIZE),
              Long.class);
      if (ids.isEmpty()) break;
      transaction.executeWithoutResult(status -> mint(ids, false));
      cursor = ids.getLast();
      if (ids.size() < BATCH_SIZE) break;
    }
    log.info("Group invite token backfill finished with {} missing tokens", missingCount());
  }

  private long missingCount() {
    return jdbc.getJdbcTemplate()
        .queryForObject("SELECT COUNT(*) FROM chat WHERE invite_token IS NULL", Long.class);
  }

  /** Called for missing tokens on visible consultant rows only. Never write in read-only mode. */
  public Map<Long, String> tokensFor(Collection<Long> chatIds) {
    var ids = chatIds.stream().filter(Objects::nonNull).distinct().sorted().toList();
    if (ids.isEmpty()) return Map.of();
    if (mode == Mode.READ_ONLY) {
      log.warn("Omitting {} missing group invitations after the read-only migration", ids.size());
      return Map.of();
    }
    var tokens = new HashMap<Long, String>();
    for (var batch : Lists.partition(ids, BATCH_SIZE)) {
      transaction.executeWithoutResult(status -> tokens.putAll(mint(batch, true)));
    }
    return Map.copyOf(tokens);
  }

  private Map<Long, String> mint(List<Long> ids, boolean requireAll) {
    var rows =
        jdbc.query(
            "SELECT id, invite_token FROM chat WHERE id IN (:ids) ORDER BY id FOR UPDATE",
            Map.of("ids", ids),
            (resultSet, rowNumber) ->
                new LockedToken(resultSet.getLong("id"), resultSet.getString("invite_token")));
    if (requireAll && rows.size() != ids.size()) {
      throw new NotFoundException("Chat not found");
    }
    var tokens = new HashMap<Long, String>();
    var missing =
        rows.stream()
            .filter(row -> row.token() == null)
            .map(row -> new LockedToken(row.chatId(), GroupChatInviteTokens.newToken()))
            .toList();
    rows.stream()
        .filter(row -> row.token() != null)
        .forEach(row -> tokens.put(row.chatId(), row.token()));
    if (!missing.isEmpty()) {
      jdbc.getJdbcTemplate()
          .batchUpdate(
              "UPDATE chat SET invite_token = ? WHERE id = ? AND invite_token IS NULL",
              new BatchPreparedStatementSetter() {
                @Override
                public void setValues(java.sql.PreparedStatement statement, int index)
                    throws java.sql.SQLException {
                  statement.setString(1, missing.get(index).token());
                  statement.setLong(2, missing.get(index).chatId());
                }

                @Override
                public int getBatchSize() {
                  return missing.size();
                }
              });
      missing.forEach(row -> tokens.put(row.chatId(), row.token()));
    }
    return tokens;
  }
}
