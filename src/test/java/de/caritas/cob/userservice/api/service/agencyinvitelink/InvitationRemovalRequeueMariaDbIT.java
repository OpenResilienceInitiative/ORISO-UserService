package de.caritas.cob.userservice.api.service.agencyinvitelink;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import javax.xml.parsers.DocumentBuilderFactory;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * ORISO-UserService#2070: the change set that makes removals of a deleted unit's invitations due
 * again, on a real MariaDB. It works on temporary tables of the same names, which hide the real
 * ones from this connection only.
 */
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
class InvitationRemovalRequeueMariaDbIT {

  private static final String CHANGE_SET =
      "db/changelog/changeset/20261231_requeue_invitation_removals_2070/changeSet.xml";

  @Test
  void removalsOfADeletedUnitsInvitationsAreDueAgain() throws Exception {
    try (var connection = connect();
        var statement = connection.createStatement()) {
      // The schema the change set meets, as Liquibase builds it.
      new Liquibase(
              "db/changelog/userservice-master.xml",
              new ClassLoaderResourceAccessor(),
              DatabaseFactory.getInstance()
                  .findCorrectDatabaseImplementation(new JdbcConnection(connect())))
          .update("dev,seed");
      for (var table :
          new String[] {
            "direct_invitation_member", "agency_invite_link", "session", "deletion_audit_log"
          }) {
        statement.execute("CREATE TEMPORARY TABLE copy_" + table + " LIKE " + table);
        statement.execute("ALTER TABLE copy_" + table + " RENAME TO " + table);
      }
      statement.execute(
          "INSERT INTO session (id, user_id, consulting_type, postcode, status)"
              + " VALUES (1, 'u', 1, '12345', 1)");
      link(statement, 1, 7, 70, "DISABLED");
      link(statement, 2, 8, 80, "DISABLED");
      link(statement, 3, 9, 90, "DISABLED");
      link(statement, 4, 7, 70, "EXPIRED");
      deleted(statement, "AGENCY", 70);
      deleted(statement, "TENANT", 8);
      member(statement, 1, 1, 1, true);
      member(statement, 2, 2, 1, true);
      member(statement, 3, 3, 1, true);
      member(statement, 4, 4, 1, true);
      member(statement, 5, 1, 2, true);
      member(statement, 6, 1, 1, false);

      statement.execute(sqlOfTheChangeSet());

      var due = new java.util.ArrayList<Long>();
      try (var rows =
          statement.executeQuery(
              "SELECT id FROM direct_invitation_member WHERE removed_at IS NULL"
                  + " AND revoke_due_at IS NOT NULL ORDER BY id")) {
        while (rows.next()) {
          due.add(rows.getLong(1));
        }
      }
      // Not: 3 live unit, 4 link still on, 5 conversation gone, 6 stays in a shared one.
      assertThat(due).containsExactly(1L, 2L);
    }
  }

  private static Connection connect() throws SQLException {
    return DriverManager.getConnection(
        System.getenv("LIQUIBASE_IT_DB_URL"),
        System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"),
        System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
  }

  private static String sqlOfTheChangeSet() throws Exception {
    try (var xml = Thread.currentThread().getContextClassLoader().getResourceAsStream(CHANGE_SET)) {
      return DocumentBuilderFactory.newInstance()
          .newDocumentBuilder()
          .parse(xml)
          .getElementsByTagName("sql")
          .item(0)
          .getTextContent();
    }
  }

  private static void link(Statement statement, int id, int tenant, int agency, String status)
      throws SQLException {
    statement.execute(
        "INSERT INTO agency_invite_link (id, token, tenant_id, agency_id, link_kind, chat_type,"
            + " anonymity, created_by_user_id, create_date, status, joins_existing_session) VALUES ("
            + id
            + ", 'token-"
            + id
            + "', "
            + tenant
            + ", "
            + agency
            + ", 'COUNSELLOR', 'VIDEO', 'NONE', 'c', UTC_TIMESTAMP(), '"
            + status
            + "', 0)");
  }

  private static void deleted(Statement statement, String type, int id) throws SQLException {
    statement.execute(
        "INSERT INTO deletion_audit_log (actor_role, target_type, target_id, outcome, create_date)"
            + " VALUES ('SYSTEM', '"
            + type
            + "', '"
            + id
            + "', 'SCHEDULED', UTC_TIMESTAMP())");
  }

  private static void member(Statement statement, int id, int link, int session, boolean guest)
      throws SQLException {
    statement.execute(
        "INSERT INTO direct_invitation_member (id, session_id, user_id, invite_link_id, guest,"
            + " joined_at, removed_at, version) VALUES ("
            + id
            + ", "
            + session
            + ", 'guest-"
            + id
            + "', "
            + link
            + ", "
            + (guest ? 1 : 0)
            + ", UTC_TIMESTAMP(), UTC_TIMESTAMP(), 0)");
  }
}
