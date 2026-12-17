package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.production.core.stockunit.dto.StockUnitSelectionProblem;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.SpecVersion;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Publishes the 409 of a stock-unit selection command so that a generated client can tell the two
 * kinds apart by their literal {@code code} (QC-STOP-1 R6, R7): {@code StockUnitSelectionProblem}
 * with {@code code: STOCK_UNIT_SELECTION_INVALID} and a required, non-empty {@code
 * invalidStockUnits}, or the operation's own general conflict problem whose {@code code} is the
 * closed list of request, context and write refusals. The two alternatives never share a code.
 */
public final class StockUnitSelectionOpenApi {

  static final String SELECTION_SCHEMA = "StockUnitSelectionProblem";
  private static final String REF_PREFIX = "#/components/schemas/";
  private static final List<String> MEDIA_TYPES =
      List.of(
          org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE,
          org.springframework.http.MediaType.APPLICATION_JSON_VALUE);

  private StockUnitSelectionOpenApi() {}

  /**
   * Gives the operation's 409 the two alternatives and closes the code of each.
   *
   * @param operationId the selection command
   * @param conflictSchema the name of the operation's general conflict problem schema
   * @param generalCodes every other 409 code the operation can answer
   * @param description the 409 description
   */
  public static void publish(
      OpenAPI openApi,
      String operationId,
      String conflictSchema,
      List<String> generalCodes,
      String description) {
    if (generalCodes.contains(StockUnitSelectionProblem.CODE)) {
      throw new IllegalArgumentException("A general conflict cannot use the selection code");
    }
    Map<String, Schema> schemas =
        openApi.getComponents() == null ? null : openApi.getComponents().getSchemas();
    if (schemas == null
        || !schemas.containsKey(SELECTION_SCHEMA)
        || !schemas.containsKey(conflictSchema)) {
      return;
    }
    closeCode(schemas.get(SELECTION_SCHEMA), List.of(StockUnitSelectionProblem.CODE));
    requireNonEmptyList(schemas.get(SELECTION_SCHEMA));
    closeCode(schemas.get(conflictSchema), generalCodes);
    Operation operation = find(openApi, operationId);
    if (operation == null || operation.getResponses() == null) {
      return;
    }
    Content content = new Content();
    for (String mediaType : MEDIA_TYPES) {
      content.addMediaType(
          mediaType, new MediaType().schema(alternatives(SELECTION_SCHEMA, conflictSchema)));
    }
    operation
        .getResponses()
        .addApiResponse("409", new ApiResponse().description(description).content(content));
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void closeCode(Schema problem, List<String> codes) {
    if (problem.getProperties() == null) {
      problem.setProperties(new java.util.LinkedHashMap<>());
    }
    Schema code = schema(problem.getSpecVersion());
    code.setTypes(new LinkedHashSet<>(List.of("string")));
    code.setType("string");
    code.setEnum(new ArrayList<>(codes));
    code.setDescription(
        codes.size() == 1 ? "Always " + codes.getFirst() : "Stable code of the refusal");
    problem.getProperties().put("code", code);
    require(problem, "code");
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void requireNonEmptyList(Schema problem) {
    Schema list =
        problem.getProperties() == null
            ? null
            : (Schema) problem.getProperties().get(StockUnitSelectionProblem.INVALID_STOCK_UNITS);
    if (list != null) {
      list.setMinItems(1);
    }
    require(problem, StockUnitSelectionProblem.INVALID_STOCK_UNITS);
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void require(Schema problem, String property) {
    List<String> required =
        problem.getRequired() == null ? new ArrayList<>() : new ArrayList<>(problem.getRequired());
    if (!required.contains(property)) {
      required.add(property);
      problem.setRequired(required);
    }
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static Schema alternatives(String first, String second) {
    Schema oneOf = schema(SpecVersion.V31);
    List<Schema> members = new ArrayList<>();
    for (String name : List.of(first, second)) {
      Schema reference = schema(SpecVersion.V31);
      reference.set$ref(REF_PREFIX + name);
      members.add(reference);
    }
    oneOf.setOneOf(members);
    return oneOf;
  }

  private static Operation find(OpenAPI openApi, String operationId) {
    if (openApi.getPaths() == null) {
      return null;
    }
    for (PathItem path : openApi.getPaths().values()) {
      for (Operation operation : path.readOperations()) {
        if (Objects.equals(operationId, operation.getOperationId())) {
          return operation;
        }
      }
    }
    return null;
  }

  private static Schema<Object> schema(SpecVersion version) {
    Schema<Object> schema = new Schema<>();
    schema.setSpecVersion(version == null ? SpecVersion.V31 : version);
    return schema;
  }
}
