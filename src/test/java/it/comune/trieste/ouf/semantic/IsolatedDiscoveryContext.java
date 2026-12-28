package it.comune.trieste.ouf.semantic;

import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;

/** Each Spring context owns a separate database, including its queue and frame. */
@DirtiesContext
@ContextConfiguration(initializers=IsolatedDiscoveryContext.Installation.class)
public abstract class IsolatedDiscoveryContext {
  public static class Installation implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    @Override public void initialize(ConfigurableApplicationContext context){
      var database=new IsolatedSemanticDatabase();
      try{
        TestPropertyValues.of("spring.datasource.url="+database.create()).applyTo(context);
        context.getBeanFactory().registerSingleton("discoveryTestDatabase",database);
      }catch(SQLException failure){
        throw new IllegalStateException("Cannot create isolated discovery database",failure);
      }
    }
  }

  @AfterAll protected static void release(@Autowired IsolatedSemanticDatabase database,
                                          @Autowired DataSource source) throws SQLException {
    database.release(source);
  }
}
