package it.comune.trieste.ouf.semantic.application;

import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Select the live SQL entry point for both direct and proposal validations. */
@Service
@Primary
@ConditionalOnProperty(name = "ouf.semantic.row-model.live-catalog", havingValue = "true")
class LiveValidationService extends ValidationService {
  private final JdbcClient db;

  LiveValidationService(JdbcClient db, SemanticReadService reads, com.fasterxml.jackson.databind.ObjectMapper json) {
    super(db, reads, json);
    this.db = db;
  }

  @Override @Transactional
  public Map<String,Object> validate(UUID revision, String actor) {
    var run = db.sql("select ouf_sem.validate_live_revision(:r,:a)")
        .param("r", revision).param("a", actor).query(UUID.class).single();
    return validation(run);
  }
}
