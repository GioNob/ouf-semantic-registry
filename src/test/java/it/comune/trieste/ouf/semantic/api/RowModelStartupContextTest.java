package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelMirror;
import it.comune.trieste.ouf.semantic.application.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties={
    "spring.datasource.username=fixture","spring.datasource.password=fixture",
    "management.endpoint.health.group.cutover.include=livenessState,readinessState,db",
    "ouf.iam.enabled=true","ouf.iam.audience=fixture","ouf.semantic.providers.catalogs=",
    "OUF_SEM_ROW_MODEL_ENABLED=true","OUF_SEM_ROW_MODEL_REMOTE_ENABLED=true","OUF_SEM_ROW_MODEL_V2_ENABLED=true",
    "OUF_SEM_ROW_MODEL_LIVE_CATALOG=true","OUF_ONTOPIA_PUBLICATION_ENABLED=true","OUF_ONTOPIA_PUBLICATION_POLICY_REF=D-180",
    "OUF_ONTOPIA_MIRROR_ENABLED=true","OUF_SEM_ROW_MODEL_TENANT=tenant-a",
    "OUF_SEM_ROW_MODEL_ONBOARDING_CLIENT=onboarding-fixture","OUF_SEM_ROW_MODEL_CLIENT_ID=semantic-fixture",
    "OUF_SEM_ROW_MODEL_TOKEN_ENDPOINT=https://fixture.invalid/token",
    "OUF_SEM_ROW_MODEL_ATTEST_URI=https://fixture.invalid/api/internal/v2/onboarding/row-model/attest",
    "OUF_SEM_ROW_MODEL_INVALIDATE_URI=https://fixture.invalid/api/internal/v2/onboarding/row-model/catalog-changed"})
@Import(StartupContextTest.Offline.class)
@AutoConfigureMockMvc
@DirtiesContext
class RowModelStartupContextTest {
  @TempDir static Path temp;
  @MockitoBean JwtDecoder jwtDecoder;

  @DynamicPropertySource static void installation(DynamicPropertyRegistry properties) throws Exception {
    var mirror=temp.resolve("mirror");
    RowModelMirror.load(mirror,"""
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        <https://w3id.org/italia/onto/Fixture> a owl:Ontology .
        <https://w3id.org/italia/onto/Fixture/Item> a owl:Class .
        """);
    var credential=Files.writeString(temp.resolve("client"),"fixture");
    if(credential.getFileSystem().supportedFileAttributeViews().contains("posix"))
      Files.setPosixFilePermissions(credential,PosixFilePermissions.fromString("rw-------"));
    var key=Files.write(temp.resolve("csv"),new byte[32]);
    properties.add("OUF_ONTOPIA_SNAPSHOT_DIRECTORY",mirror::toString);
    properties.add("OUF_ONTOPIA_MANIFEST_SHA256",RowModelMirror.settings(mirror)::manifestSha256);
    properties.add("OUF_SEM_ROW_MODEL_CATALOG_FILE",temp.resolve("catalog.json")::toString);
    properties.add("OUF_SEM_ROW_MODEL_RELEASE_FILE",temp.resolve("release.json")::toString);
    properties.add("OUF_SEM_ROW_MODEL_CLIENT_SECRET_FILE",credential::toString);
    properties.add("OUF_SEM_ROW_MODEL_CSV_KEY_FILE",key::toString);
  }

  @Test void remoteV2StartsWithDiscoveryWhileDatabaseIsOffline(@Autowired ApplicationContext context,
      @Autowired MockMvc http) throws Exception {
    for(var type : java.util.List.of(RowModelApi.class,RowModelRecoveryApi.class,DiscoveryLocalCatalog.class,
        DiscoveryJobService.class,DiscoveryService.class,SemanticReadService.class))
      assertThat(context.getBean(type)).isNotNull();
    assertThat(context.getBean(StartupDatabase.class).started()).isFalse();
    http.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    http.perform(get("/actuator/health/readiness")).andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.components.db.details.DATABASE").value("WAITING"));
  }
}
