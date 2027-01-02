package it.comune.trieste.ouf.semantic.api;

import org.springframework.test.context.TestPropertySource;

/** Same installed profile with live catalogues, where discovery asks Onboarding for the current meaning. */
@TestPropertySource(properties="OUF_SEM_CSV_EXTERNAL_DISCOVERY_V2_ENABLED=true")
class ExternalDiscoveryStartupContextTest extends RowModelStartupContextTest {}
