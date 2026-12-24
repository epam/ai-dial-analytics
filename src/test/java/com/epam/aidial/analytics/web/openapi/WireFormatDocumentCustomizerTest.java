package com.epam.aidial.analytics.web.openapi;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.Discriminator;
import io.swagger.v3.oas.models.media.JsonSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link WireFormatDocumentCustomizer} on a hand-built document. The published document is pinned by
 * {@code OpenApiPublishedContractIntegrationTest}; this covers the shapes it corrects and the ones it leaves alone.
 */
class WireFormatDocumentCustomizerTest {

    private static final String REF = "#/components/schemas/";

    @Test
    void oneOfOfTheMappedSubtypesTakesTheBaseDiscriminator() {
        final OpenAPI openApi = document();

        new WireFormatDocumentCustomizer().customise(openApi);

        final Schema<?> member = property(openApi, "Holder", "shape");
        assertThat(member.getDiscriminator().getPropertyName()).isEqualTo("kind");
        assertThat(member.getDiscriminator().getMapping()).containsExactlyInAnyOrderEntriesOf(Map.of("a", REF + "A", "b", REF + "B"));
        final Schema<?> body = openApi.getPaths().get("/shapes").getGet().getResponses().get("200").getContent().get("application/json").getSchema();
        assertThat(body.getDiscriminator()).as("a oneOf in a response body is corrected too").isNotNull();
    }

    @Test
    void oneOfOfOtherSchemasIsLeftAlone() {
        final OpenAPI openApi = document();

        new WireFormatDocumentCustomizer().customise(openApi);

        assertThat(property(openApi, "Holder", "partial").getDiscriminator()).as("only some of the subtypes").isNull();
        assertThat(property(openApi, "Holder", "inline").getDiscriminator()).as("a member that is no reference").isNull();
    }

    @Test
    void nullableReferenceBecomesOneOfTheReferenceAndNull() {
        final OpenAPI openApi = document();

        new WireFormatDocumentCustomizer().customise(openApi);

        final Schema<?> member = property(openApi, "Holder", "maybe");
        assertThat(member.get$ref()).isNull();
        assertThat(member.getTypes()).isNull();
        assertThat(member.getDescription()).isEqualTo("A or null");
        assertThat(member.getOneOf()).hasSize(2);
        assertThat(member.getOneOf().get(0).get$ref()).isEqualTo(REF + "A");
        assertThat(member.getOneOf().get(1).getTypes()).containsExactly("null");
        assertThat(property(openApi, "Holder", "plain").get$ref()).as("a reference that admits no null").isEqualTo(REF + "A");
    }

    @Test
    void nullableUnionTakesNullAsOneMoreMember() {
        final OpenAPI openApi = document();

        new WireFormatDocumentCustomizer().customise(openApi);

        final Schema<?> member = property(openApi, "Holder", "either");
        assertThat(member.getTypes()).isNull();
        assertThat(member.getOneOf()).hasSize(3);
        assertThat(member.getOneOf().get(0).getTypes()).containsExactly("array");
        assertThat(member.getOneOf().get(1).get$ref()).isEqualTo(REF + "A");
        assertThat(member.getOneOf().get(2).getTypes()).containsExactly("null");
        assertThat(property(openApi, "Holder", "inline").getOneOf()).as("a union that admits no null").hasSize(2);
    }

    @Test
    void objectWithNoMembersAdmitsAnyMembers() {
        final OpenAPI openApi = document();

        new WireFormatDocumentCustomizer().customise(openApi);

        assertThat(property(openApi, "Holder", "settings").getAdditionalProperties()).isEqualTo(true);
        assertThat(property(openApi, "Holder", "settings").getTypes()).containsExactly("object", "null");
        final Schema<?> body = openApi.getPaths().get("/shapes").getPost().getRequestBody().getContent().get("application/json").getSchema();
        assertThat(body.getAdditionalProperties()).as("a free-form request body").isEqualTo(true);
        assertThat(openApi.getComponents().getSchemas().get("Holder").getAdditionalProperties()).as("an object with members").isNull();
        assertThat(property(openApi, "Holder", "closed").getAdditionalProperties()).as("additionalProperties already set").isEqualTo(false);
        assertThat(openApi.getComponents().getSchemas().get("A").getAdditionalProperties()).as("a schema with no type").isNull();
    }

    private static OpenAPI document() {
        final JsonSchema base = new JsonSchema();
        final Discriminator discriminator = new Discriminator().propertyName("kind");
        discriminator.setMapping(Map.of("a", REF + "A", "b", REF + "B"));
        base.setDiscriminator(discriminator);
        final JsonSchema holder = new JsonSchema();
        holder.addProperty("shape", oneOf(ref("B"), ref("A")));
        holder.addProperty("partial", oneOf(ref("A")));
        holder.addProperty("inline", oneOf(ref("A"), new JsonSchema().typesItem("string")));
        final Schema<?> maybe = ref("A");
        maybe.setTypes(Set.of("null"));
        maybe.setDescription("A or null");
        holder.addProperty("maybe", maybe);
        holder.addProperty("plain", ref("A"));
        final Schema<?> either = oneOf(new JsonSchema().typesItem("array"), ref("A"));
        either.setTypes(Set.of("null"));
        holder.addProperty("either", either);
        final JsonSchema settings = new JsonSchema();
        settings.setTypes(new LinkedHashSet<>(List.of("object", "null")));
        holder.addProperty("settings", settings);
        final JsonSchema closed = new JsonSchema();
        closed.addType("object");
        closed.setAdditionalProperties(false);
        holder.addProperty("closed", closed);
        holder.addType("object");
        final JsonSchema freeBody = new JsonSchema();
        freeBody.addType("object");
        final ApiResponse response = new ApiResponse().content(new Content().addMediaType("application/json",
                new MediaType().schema(oneOf(ref("A"), ref("B")))));
        return new OpenAPI()
                .components(new Components().schemas(new LinkedHashMap<>(Map.of("Base", base, "A", new JsonSchema(), "B", new JsonSchema(),
                        "Holder", holder))))
                .paths(new Paths().addPathItem("/shapes", new PathItem()
                        .get(new Operation().responses(new ApiResponses().addApiResponse("200", response)))
                        .post(new Operation().requestBody(new RequestBody().content(new Content().addMediaType("application/json",
                                new MediaType().schema(freeBody)))))));
    }

    private static Schema<?> ref(String name) {
        return new JsonSchema().$ref(REF + name);
    }

    private static Schema<?> oneOf(Schema<?>... members) {
        final JsonSchema schema = new JsonSchema();
        List.of(members).forEach(schema::addOneOfItem);
        return schema;
    }

    private static Schema<?> property(OpenAPI openApi, String schema, String member) {
        return (Schema<?>) openApi.getComponents().getSchemas().get(schema).getProperties().get(member);
    }
}
