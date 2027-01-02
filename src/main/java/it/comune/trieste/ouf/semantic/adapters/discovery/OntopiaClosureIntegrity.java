package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.io.IOException;

/** The complete closure does not match the admitted snapshot. */
public final class OntopiaClosureIntegrity extends IOException {
  OntopiaClosureIntegrity(String code) { super(code); }
}
