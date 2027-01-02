package it.comune.trieste.ouf.semantic.application;

import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Select the live SQL entry point for both direct and proposal validations. */
@Service
@Primary
@ConditionalOnProperty(name = "ouf.semantic.row-model.live-catalog", havingValue = "true")
class LiveValidationService extends ValidationService {
  private final JdbcClient db;

  LiveValidationService(JdbcClient db, SemanticReadService reads, com.fasterxml.jackson.databind.ObjectMapper json,
      TermGovernanceRules termRules) {
    super(db, reads, json, termRules);
    this.db = db;
  }

  @Override protected UUID runValidation(UUID revision, String actor) {
    return db.sql("select ouf_sem.validate_live_revision(:r,:a)")
        .param("r", revision).param("a", actor).query(UUID.class).single();
  }
}
