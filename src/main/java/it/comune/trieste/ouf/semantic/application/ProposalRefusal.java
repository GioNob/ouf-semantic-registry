package it.comune.trieste.ouf.semantic.application;

/**
 * The content of a proposal is wrong and only its author can correct it. Raised where the content is checked,
 * never for a malformed request, a broken pin or two modules that disagree: those stay plain
 * IllegalArgumentException, and the caller must not read them as a correction.
 */
public final class ProposalRefusal extends IllegalArgumentException {
  /** The closed set that crosses the boundary. A caller waits on a code that it does not know. */
  public enum Reason {
    GROUP_REASON, GROUP_CONDITION, NO_RECORD_GROUP, DUPLICATE_DEFAULT, RECORD_KEY, RECORD_GROUP_REF,
    KEY_SCOPE, KEY_UNIQUENESS_OR_MINIMALITY,
    CSV_LOCAL_KEY_INVALID, CSV_LOCAL_KEY_USAGE, CSV_RECORD_PROPERTY_REQUIRED,
    CSV_ROW_NUMBER_MIXED, CSV_ROW_NUMBER_USAGE,
    NODE_KEY, NODE_SCOPE, NODE_PORTION, NODE_CYCLE, UNKNOWN_PARENT, ROOT_SHADOW,
    LEAF_COVERAGE, INPUT_DEPENDENCY, EXCLUDED_DEPENDENCY, EXCLUDED_CONDITION,
    TRANSFORM_TYPE, LIST_TYPE, LIST_TARGET, LIST_DEPENDENCY, PAIR_FIELD,
    CODELIST_COVERAGE, CODELIST_PERIOD, ROW_SIZE
  }

  public final Reason reason;

  /** The message names the failed check for the operator. It stays inside this module. */
  ProposalRefusal(String check, Reason reason) {
    super(check);
    this.reason = reason;
  }
}
