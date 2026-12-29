package de.caritas.cob.userservice.api.admin.service;

import jakarta.persistence.EntityManagerFactory;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Agency edits must really commit so the after-commit room membership listener runs. Keep one
 * private H2 database per context and reseed it between methods instead of wrapping tests in a
 * rollback transaction. Spring resets the Mockito beans between methods.
 */
@Execution(ExecutionMode.SAME_THREAD)
@DirtiesContext
@TestPropertySource(
    properties = {
      "spring.jpa.properties.hibernate.hbm2ddl.halt_on_error=true",
      "spring.datasource.url=jdbc:h2:mem:agency-relations-${random.uuid};DB_CLOSE_DELAY=-1;"
          + "DB_CLOSE_ON_EXIT=FALSE;MODE=MariaDB;NON_KEYWORDS=USER,VALUE,DAY"
    })
public abstract class AgencyRelationFixture {

  @Autowired private EntityManagerFactory entities;

  @BeforeEach
  protected void prepareAgencyDatabase(@Autowired DataSource dataSource) throws SQLException {
    try (var connection = dataSource.getConnection()) {
      if (!connection.getMetaData().getURL().startsWith("jdbc:h2:mem:agency-relations-")) {
        throw new IllegalStateException("Expected a private agency relation test database");
      }
    }
    entities.getSchemaManager().truncate();
    new ResourceDatabasePopulator(new ClassPathResource("database/UserServiceDatabase.sql"))
        .execute(dataSource);
  }
}
