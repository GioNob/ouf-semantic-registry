package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.file.*;
import java.time.*;
import javax.crypto.KeyGenerator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

/** CI only. Run against the classes, schemas and JDBC libraries extracted from the candidate image. */
public class RowModelCandidate {
  public static void main(String[] args) throws Exception {
    var ds = new DriverManagerDataSource(System.getenv("OUF_SEM_DB_URL"),
        System.getenv("OUF_SEM_DB_USER"), System.getenv("OUF_SEM_DB_PASSWORD"));
    var db = new JdbcTemplate(ds);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    var vectors = Path.of(args[0]);
    var hashes = read(Files.readAllBytes(vectors.resolve("impronte.json")));
    require(hashes.size() == 51, "INVENTORY");
    for (var entry : hashes.properties()) {
      var path = vectors.resolve(entry.getKey()).normalize();
      require(path.startsWith(vectors) && hash(read(Files.readAllBytes(path))).equals(entry.getValue().asText()),
          "VECTOR_HASH");
    }
    var vector = read(Files.readAllBytes(vectors.resolve("casi-riferimento/csv.json")));
    var model = (com.fasterxml.jackson.databind.node.ObjectNode) vector.path("model");
    validate(model);
    var binding = RowModelAssessmentService.binding(model);
    require(model.at("/result/binding").equals(JSON.valueToTree(binding)), "BINDING");
    var generator = KeyGenerator.getInstance("AES");
    generator.init(256);
    var clock = Clock.systemUTC();
    var key = generator.generateKey();
    var store = new RowModelCsvStore(db, tx, key, clock);
    var page = JSON.createObjectNode().put("profileHash", binding.profileHash()).put("offset", 0).put("nextOffset", 1);
    page.putArray("notRecords");
    var columns = page.putObject("columns");
    var cells = vector.at("/input/csv").asText().lines().skip(1).findFirst().orElseThrow().split(";");
    columns.putArray("sigla").add(cells[0]);
    columns.putArray("titolo").add(cells[1]);
    var claim = store.open("fixture", binding.basisHash());
    store.append(claim, claim.cursor(), 1, canonical(page).getBytes(UTF_8));
    store.pause(claim, Duration.ofMinutes(5));
    var resumed = new RowModelCsvStore(db, tx, key, Clock.offset(clock, Duration.ofMinutes(6)));
    var retry = resumed.open("fixture", binding.basisHash());
    require(read(resumed.load(retry, 0)).equals(page) && retry.cursor().offset() == 1, "RESUME");
    resumed.complete(retry); // Drain the only readable prefix before losing the ephemeral key.
    var intent = RowModelCsvStore.intent(JSON.valueToTree(binding));
    store.block(store.open("denied", intent));
    try {
      resumed.open("denied", intent);
      throw new AssertionError("Reopened a blocked assessment");
    } catch (RowModelRemote.Stale expected) {
      // The terminal fence must still be present after the previous binary runs.
    }
    // A stop written before V39 cannot be told from a true one: one full verification, then final.
    store.block(store.open("inherited", binding.basisHash()));
    var later = new RowModelCsvStore(db, tx, key, Clock.offset(clock, Duration.ofMinutes(12)));
    resumed.block(resumed.open("inherited", intent));
    try {
      later.open("inherited", intent);
      throw new AssertionError("Reopened an inherited stop twice");
    } catch (RowModelRemote.Stale expected) {
      // Final, as any other.
    }
    var sample = read(Files.readAllBytes(vectors.resolve("casi-riferimento/prima.json")));
    var proof = JSON.createObjectNode().put("profileHash", sample.at("/model/result/binding/profileHash").asText())
        .put("policyHash", hash(sample.at("/model/plan/leaves/1/codelist"))).put("basis", "ENUM");
    var tenant = model.get("tenant").asText();
    var ref = new RowModelProofs(db).save(tenant, proof);
    require(ref.equals(new RowModelProofs(db).save(tenant, proof)), "PROOF_REPLAY");
  }
}
