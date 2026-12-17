package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The 409 alternatives of a selection command never share a code (QC-STOP-1 R6, R7). */
class StockUnitSelectionOpenApiTest {

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  void theSelectionAndTheGeneralConflictEachGetALiteralCodeAndThe409OffersBoth() {
    OpenAPI openApi = document();

    StockUnitSelectionOpenApi.publish(
        openApi, "reserve", "GeneralProblem", List.of("WORK_ORDER_NOT_RESERVABLE"), "Conflict");

    Map<String, Schema> schemas = openApi.getComponents().getSchemas();
    Schema selection = schemas.get("StockUnitSelectionProblem");
    assertThat(((Schema) selection.getProperties().get("code")).getEnum())
        .containsExactly("STOCK_UNIT_SELECTION_INVALID");
    assertThat(selection.getRequired()).contains("code", "invalidStockUnits");
    assertThat(((Schema) selection.getProperties().get("invalidStockUnits")).getMinItems())
        .isEqualTo(1);
    Schema general = schemas.get("GeneralProblem");
    assertThat(((Schema) general.getProperties().get("code")).getEnum())
        .containsExactly("WORK_ORDER_NOT_RESERVABLE");
    var content =
        openApi.getPaths().get("/reserve").getPost().getResponses().get("409").getContent();
    assertThat(content).containsOnlyKeys("application/problem+json", "application/json");
    content
        .values()
        .forEach(
            media ->
                assertThat(((List<Schema>) media.getSchema().getOneOf()))
                    .extracting(Schema::get$ref)
                    .containsExactly(
                        "#/components/schemas/StockUnitSelectionProblem",
                        "#/components/schemas/GeneralProblem"));
    assertThat(openApi.getPaths().get("/reserve").getPost().getResponses()).containsKey("201");
  }

  @Test
  void aGeneralConflictCannotClaimTheSelectionCode() {
    assertThatThrownBy(
            () ->
                StockUnitSelectionOpenApi.publish(
                    document(),
                    "reserve",
                    "GeneralProblem",
                    List.of("STOCK_UNIT_SELECTION_INVALID"),
                    "Conflict"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @SuppressWarnings({"rawtypes"})
  private static OpenAPI document() {
    Map<String, Schema> selectionProperties = new LinkedHashMap<>();
    selectionProperties.put("code", new StringSchema());
    selectionProperties.put("invalidStockUnits", new ArraySchema());
    Map<String, Schema> generalProperties = new LinkedHashMap<>();
    generalProperties.put("code", new StringSchema());
    Components components =
        new Components()
            .addSchemas("StockUnitSelectionProblem", new Schema<>().properties(selectionProperties))
            .addSchemas("GeneralProblem", new Schema<>().properties(generalProperties));
    ApiResponses responses =
        new ApiResponses()
            .addApiResponse("201", new ApiResponse().description("Created"))
            .addApiResponse("409", new ApiResponse().description("Conflict"));
    Operation post = new Operation().operationId("reserve").responses(responses);
    return new OpenAPI()
        .components(components)
        .paths(new Paths().addPathItem("/reserve", new PathItem().post(post)));
  }
}
