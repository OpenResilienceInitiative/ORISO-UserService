package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MariaDbNamedLockTest {

  @ParameterizedTest
  @ValueSource(ints = {0, 1})
  void onlyAnExplicitZeroIsATimeout(int code) throws SQLException {
    var result = mock(ResultSet.class);
    when(result.next()).thenReturn(true);
    when(result.getInt(1)).thenReturn(code);
    assertThat(MariaDbNamedLock.tryAcquire(database(result), "lock", 1)).isEqualTo(code == 1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void missingRowOrSqlNullIsADatabaseFailure(boolean row) throws SQLException {
    var result = mock(ResultSet.class);
    when(result.next()).thenReturn(row);
    when(result.wasNull()).thenReturn(true);
    var connection = database(result);
    assertThatThrownBy(() -> MariaDbNamedLock.tryAcquire(connection, "lock", 1))
        .isInstanceOf(SQLException.class);
  }

  private Connection database(ResultSet result) throws SQLException {
    var statement = mock(PreparedStatement.class);
    when(statement.executeQuery()).thenReturn(result);
    var connection = mock(Connection.class);
    when(connection.prepareStatement("SELECT GET_LOCK(?, ?)")).thenReturn(statement);
    return connection;
  }
}
