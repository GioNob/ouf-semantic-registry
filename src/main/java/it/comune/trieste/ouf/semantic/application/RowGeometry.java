package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.ibm.icu.lang.UCharacter;
import java.io.IOException;
import java.math.*;
import java.util.*;
import java.util.regex.*;

/** The 2D CSV subset of Ingestion ValueGeometry.Wkt. No reprojection or topology repair. */
final class RowGeometry {
  static final String READER = "WKT_V1";
  static final String RANGE = "http://www.opengis.net/ont/geosparql#geoJSONLiteral";
  static final int MAX_CHARACTERS = 1_000_000, MAX_VERTICES = 20_000;
  private static final String INVALID = "SPATIAL_INVALID_GEOMETRY";
  private static final Pattern NAME = Pattern.compile("[a-zA-Z]+");
  private static final Pattern NUMBER = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
  private static final List<String> TYPES = List.of("Point", "LineString", "Polygon",
      "MultiPoint", "MultiLineString", "MultiPolygon");

  record Value(String crs, Geometry geoJson) {}
  record Geometry(String type, List<?> coordinates) {}
  record Reading(Value value, String error) {}

  static boolean declared(JsonNode leaf) {
    return READER.equals(leaf.path("reader").textValue());
  }

  static boolean compatible(Collection<Set<String>> ranges) {
    return ranges != null && !ranges.isEmpty() && ranges.stream().allMatch(group -> group.contains(RANGE));
  }

  static Reading read(String raw, JsonNode leaf) {
    if (raw == null) return new Reading(null, null);
    if (raw.codePointCount(0, raw.length()) > MAX_CHARACTERS) return new Reading(null, INVALID);
    var parser = new RowGeometry(raw, leaf.get("transformParams"));
    try {
      if (parser.end()) return new Reading(null, null);
      var geometry = parser.geometry();
      require(parser.end());
      // A shortest double takes at most 25 ASCII bytes. Below this threshold even
      // 64 bytes per pair (including part delimiters) plus the header fit in 1 MiB.
      if (parser.vertices >= 16_000)
        require(RowModelJson.JSON.writeValueAsBytes(geometry).length <= 1_048_576);
      return new Reading(new Value(parser.crs, geometry), null);
    } catch (com.fasterxml.jackson.core.JsonProcessingException unexpected) {
      throw new IllegalStateException("GEOMETRY_SERIALIZATION", unexpected);
    } catch (IllegalArgumentException invalid) {
      return new Reading(null, parser.error);
    }
  }

  private final String text, crs;
  private final boolean swap;
  private int offset, vertices;
  private String error = INVALID;

  private RowGeometry(String raw, JsonNode params) {
    text = raw;
    crs = params.get("crs").textValue();
    swap = params.get("sourceAxisOrder").textValue().equals("YX");
  }

  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException();
  }

  private void space() {
    while (offset < text.length() && UCharacter.isUWhiteSpace(text.charAt(offset))) offset++;
  }

  private boolean end() { space(); return offset == text.length(); }

  private boolean take(char token) {
    space();
    if (offset == text.length() || text.charAt(offset) != token) return false;
    offset++;
    return true;
  }

  private String token(Pattern pattern) {
    space();
    Matcher matcher = pattern.matcher(text).region(offset, text.length());
    require(matcher.lookingAt());
    offset = matcher.end();
    return matcher.group();
  }

  private Geometry geometry() {
    String name = token(NAME);
    String type = TYPES.stream().filter(name::equalsIgnoreCase).findFirst().orElseThrow(IllegalArgumentException::new);
    require(take('(')); // EMPTY, Z, M and ZM are not positions in the derived table.
    List<?> coordinates = type.equals("Point") ? position() : sequence(type);
    require(take(')'));
    return new Geometry(type, coordinates);
  }

  // The type fixes the depth (at most three lists), even on malformed input.
  private List<?> sequence(String type) {
    var values = new ArrayList<List<?>>();
    do {
      boolean multiPoint = type.equals("MultiPoint");
      boolean nested = !multiPoint && !type.equals("LineString");
      boolean brackets = nested || multiPoint && take('(');
      if (nested) require(take('('));
      var member = switch (type) {
        case "MultiPolygon" -> sequence("Polygon");
        case "MultiLineString", "Polygon" -> sequence("LineString");
        default -> position();
      };
      if (brackets) require(take(')'));
      if (type.equals("Polygon")) require(member.size() >= 4 && member.getFirst().equals(member.getLast()));
      values.add(member);
    } while (take(','));
    if (type.equals("LineString")) require(values.size() >= 2);
    return values;
  }

  private List<Coordinate> position() {
    require(++vertices <= MAX_VERTICES);
    double a = Double.parseDouble(token(NUMBER));
    require(offset < text.length() && UCharacter.isUWhiteSpace(text.charAt(offset)));
    double b = Double.parseDouble(token(NUMBER));
    require(Double.isFinite(a) && Double.isFinite(b));
    double x = swap ? b : a, y = swap ? a : b;
    if (crs.equals("EPSG:4326") && (Math.abs(x) > 180 || Math.abs(y) > 90)) {
      error = "POINT_COORDINATE";
      throw new IllegalArgumentException();
    }
    return List.of(new Coordinate(x == 0 ? 0 : x), new Coordinate(y == 0 ? 0 : y));
  }

  @JsonSerialize(using = CoordinateSerializer.class)
  private record Coordinate(double value) {}

  // Same shortest binary64 representation as ValueGeometry.CoordinateSerializer in Ingestion.
  static final class CoordinateSerializer extends JsonSerializer<Coordinate> {
    @Override public void serialize(Coordinate coordinate, JsonGenerator generator, SerializerProvider provider)
        throws IOException {
      double value = coordinate.value();
      var decimal = BigDecimal.valueOf(value).stripTrailingZeros();
      if (decimal.precision() == 2) {
        var oneDigit = new BigDecimal(value).round(new MathContext(1, RoundingMode.HALF_EVEN));
        if (oneDigit.doubleValue() == value) decimal = oneDigit;
      }
      int exponent = decimal.precision() - decimal.scale() - 1;
      generator.writeNumber(exponent >= -6 && exponent < 21 ? decimal.toPlainString()
          : decimal.scaleByPowerOfTen(-exponent).toPlainString() + "e" + (exponent >= 0 ? "+" : "") + exponent);
    }
  }
}
