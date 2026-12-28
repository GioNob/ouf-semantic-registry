package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class RowModelReaderTest {
  @Test void completePopulationAndExactRange() {
    var limits = CsvReaderProofs.column(CsvReaderProofs.PROOFS_V1,0, List.of("-2147483648", "+2147483647"));
    assertThat(CsvReaderProofs.problem(limits, "INTEGER_V1", CsvReaderProofs.XSD+"int")).isNull();
    for (String value : List.of("-2147483649","2147483648","9223372036854775808123")) {
      var column = CsvReaderProofs.column(CsvReaderProofs.PROOFS_V1,0, List.of(value));
      assertThat(column.at("/INTEGER_V1/max").asText()).isEqualTo(value);
      assertThat(CsvReaderProofs.problem(column,"INTEGER_V1",CsvReaderProofs.XSD+"int")).isEqualTo("CSV_INT32_OUT_OF_RANGE");
      assertThat(CsvReaderProofs.problem(column,"INTEGER_V1",CsvReaderProofs.XSD+"integer")).isNull();
    }
    for (var pair : Map.of("2024-02-29","OK","2023-02-29","TARGET_VALUES_INVALID",
        "0000-01-01","TARGET_VALUES_INVALID"," ","VALUE_EVIDENCE_MISSING","","VALUE_EVIDENCE_MISSING").entrySet()) {
      var column = CsvReaderProofs.column(CsvReaderProofs.PROOFS_V1,0, List.of(pair.getKey()));
      assertThat(Objects.toString(CsvReaderProofs.problem(column,"DATE_ISO_V1",CsvReaderProofs.XSD+"date"),"OK"))
          .isEqualTo(pair.getValue());
    }
    assertThat(CsvReaderProofs.problem(CsvReaderProofs.column(CsvReaderProofs.PROOFS_V1,0,List.of("-0012")),"INTEGER_V1",
        CsvReaderProofs.XSD+"integer")).isEqualTo("CSV_READER_LEADING_ZERO");
    assertThat(CsvReaderProofs.problem(CsvReaderProofs.column(CsvReaderProofs.PROOFS_V1,0,List.of("1".repeat(257))),"INTEGER_V1",
        CsvReaderProofs.XSD+"integer")).isEqualTo("CSV_READER_LIMIT");
  }
  @Test void inventoryCoversTheSchema() throws Exception {
    var readers = new TreeSet<String>();
    samples().forEach(sample -> readers.add((String) sample.get()[0]));
    readers.addAll(List.of("VALUE_MAP_V1", "VALUE_MAP_V2", "GEOJSON_V1", "WKT_V1"));
    assertThat(RowModelJson.strings(RowModelV2Test.vector("ouf.row-model.v2.schema").at("/$defs/reader/enum")))
        .containsExactlyInAnyOrderElementsOf(readers);
  }

  @ParameterizedTest(name = "{index} {0}")
  @MethodSource("samples")
  void canonicalKeyOrRejection(String reader, String raw, String expected) {
    Object actual = RowModelValues.keyPart(raw, reader);
    assertThat(actual instanceof BigDecimal d ? d.toPlainString() : Objects.toString(actual, null)).isEqualTo(expected);
  }

  static Stream<Arguments> samples() {
    var cases = Stream.<Arguments>builder();
    String longDigits = "9".repeat(257);
    cases.add(arguments("IDENTITY", " A\u0300\u0085", "A\u0300"));
    cases.add(arguments("IDENTITY", longDigits, longDigits));
    cases.add(arguments("TEXT_NFC_TRIM_V1", "\u202fA\u0300\u3000", "À"));
    cases.add(arguments("TEXT_NFC_TRIM_V1", "\u200bA\u200b", "\u200bA\u200b"));
    cases.add(arguments("INTEGER_V1", "\u00a0+0007\u0085", "7"));
    cases.add(arguments("INTEGER_V1", longDigits, longDigits));
    cases.add(arguments("INTEGER_V1", "1.000", null));
    cases.add(arguments("INTEGER_V1", "７", null));
    cases.add(arguments("INTEGER_GROUP_DOT_V1", "-000.007", "-7"));
    cases.add(arguments("INTEGER_GROUP_DOT_V1", "1" + ".000".repeat(90), "1" + "0".repeat(270)));
    cases.add(arguments("INTEGER_GROUP_DOT_V1", "1234", null));
    cases.add(arguments("INTEGER_GROUP_DOT_V1", "1.23", null));
    for (String reader : List.of("DECIMAL_DOT_V1", "DECIMAL_COMMA_V1",
        "DECIMAL_GROUP_DOT_COMMA_V1", "DECIMAL_GROUP_COMMA_DOT_V1")) {
      boolean grouped = reader.startsWith("DECIMAL_GROUP_");
      String fraction = reader.endsWith("COMMA_V1") ? "," : ".";
      String separator = fraction.equals(",") ? "." : ",";
      String zeros = (grouped ? separator : "") + "000";
      String nines = (grouped ? separator : "") + "999";
      cases.add(arguments(reader, "99" + nines.repeat(12), "9".repeat(38)));
      cases.add(arguments(reader, "999" + nines.repeat(12), null));
      cases.add(arguments(reader, "10" + zeros.repeat(12), "1" + "0".repeat(37)));
      cases.add(arguments(reader, "100" + zeros.repeat(12), null));
      cases.add(arguments(reader, "0" + fraction + "0".repeat(17) + "10", "0." + "0".repeat(17) + "1"));
      cases.add(arguments(reader, "0" + fraction + "0".repeat(18) + "1", null));
      cases.add(arguments(reader, "\u202f-1" + fraction + "0".repeat(253) + " ", "-1"));
      cases.add(arguments(reader, "-1" + fraction + "0".repeat(254), grouped ? "-1" : null));
      cases.add(arguments(reader, "1" + separator + "23", null));
      cases.add(arguments(reader, "1e2", null));
    }
    for (String yes : List.of("SÌ", "si", "s", "VERO", "v", "true", "1"))
      cases.add(arguments("BOOLEAN_IT_V1", yes, "true"));
    for (String no : List.of("No", "n", "FALSO", "f", "false", "0"))
      cases.add(arguments("BOOLEAN_IT_V1", no, "false"));
    cases.add(arguments("BOOLEAN_IT_V1", "yes", null));
    cases.add(arguments("BOOLEAN_IT_V1", "si\u0300", null));
    cases.add(arguments("DATE_ISO_V1", "0001-01-01", "0001-01-01"));
    cases.add(arguments("DATE_ISO_V1", "0000-01-01", null));
    cases.add(arguments("DATE_ISO_V1", "+10000-01-01", null));
    cases.add(arguments("DATE_DMY_V1", "29/02/2000", "2000-02-29"));
    cases.add(arguments("DATE_DMY_V1", "29/02/1900", null));
    cases.add(arguments("DATE_DMY_V1", "01/01/0000", null));
    cases.add(arguments("DATE_DMY_DASH_V1", "01-01-0000", "0000-01-01"));
    cases.add(arguments("DATE_DMY_DASH_V1", "31-12-9999", "9999-12-31"));
    cases.add(arguments("DATE_DMY_DASH_V1", "01-01-+10000", null));
    cases.add(arguments("DATETIME_ISO_OFFSET_V1", "2026-01-01T18:00+18:00", "2026-01-01T00:00:00Z"));
    cases.add(arguments("DATETIME_ISO_OFFSET_V1", "2026-01-01T18:00:00.123456789Z", "2026-01-01T18:00:00.123456789Z"));
    for (String suffix : List.of("T18:00+18:01", "T18:00:00.1234567890Z", "T18:00:00.Z", "t18:00Z", "T18:00"))
      cases.add(arguments("DATETIME_ISO_OFFSET_V1", "2026-01-01" + suffix, null));
    cases.add(arguments("DATETIME_LOCAL_ROME_V1", "2026-03-29 01:59:59", "2026-03-29T00:59:59Z"));
    cases.add(arguments("DATETIME_LOCAL_ROME_V1", "2026-03-29T03:00", "2026-03-29T01:00:00Z"));
    for (String time : List.of("2026-03-29 02:00", "2026-10-25T02:59", "2026-01-01T01:00Z", "2026-01-01T01:00:00.1"))
      cases.add(arguments("DATETIME_LOCAL_ROME_V1", time, null));
    return cases.build();
  }
}
