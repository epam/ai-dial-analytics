package com.epam.aidial.analytics.web.openapi;

import com.epam.aidial.analytics.configuration.JsonMapperConfiguration;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.annotation.JsonValue;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.media.Schema;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link WireFormatModelConverter} on fixtures, under the OpenAPI 3.1 resolution springdoc uses. The published document
 * is pinned by {@code OpenApiPublishedContractIntegrationTest}; this covers the branches no application model reaches.
 */
class WireFormatModelConverterTest {

    @Test
    void jsonNodeMembersPublishTheirDeclaredTypesOrAnyValue() {
        final Map<String, Schema> models = resolve(NodeHolder.class);
        final Map<String, Schema> properties = models.get("NodeHolder").getProperties();

        assertThat(models).doesNotContainKey("JsonNode");
        assertThat(properties.get("free").getTypes()).as("an undeclared JsonNode is any value").isNull();
        assertThat(properties.get("free").get$ref()).isNull();
        assertThat(properties.get("count").getTypes()).containsExactly("integer");
        assertThat(properties.get("count").getFormat()).isEqualTo("int64");
        assertThat(properties.get("maybe").getTypes()).containsExactly("object", "null");
    }

    @Test
    void bodyEnumsPublishWhatTheMapperWrites() {
        final Map<String, Schema> properties = resolve(EnumHolder.class).get("EnumHolder").getProperties();

        assertThat(properties.get("plain").getEnum()).containsExactly("first_value", "second_value");
        assertThat(properties.get("pinned").getEnum()).as("a @JsonValue token is kept").containsExactly("One", "Two");
    }

    /**
     * The ids are the ones the application mapper reads: {@code names} beside {@code name}, a {@code @JsonTypeName}, the
     * default id of an unnamed subtype (its class name after the package, so a nested class keeps its outer name), and
     * the subtypes a subtype's own {@code @JsonSubTypes} adds.
     */
    @Test
    void discriminatorMapsEveryNameJacksonReads() {
        final Map<String, Schema> models = resolve(Shape.class);
        final String triangle = WireFormatModelConverterTest.class.getSimpleName() + "$Triangle";

        assertThat(models.get("Shape").getDiscriminator().getMapping()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "circle", "#/components/schemas/Circle",
                "round", "#/components/schemas/Circle",
                "sq", "#/components/schemas/Square",
                triangle, "#/components/schemas/Triangle",
                "penta", "#/components/schemas/Pentagon"));
        final JsonMapper mapper = new JsonMapperConfiguration().jsonMapper();
        final Map<String, Class<?>> read = Map.of("circle", Circle.class, "round", Circle.class, "sq", Square.class,
                triangle, Triangle.class, "penta", Pentagon.class);
        read.forEach((id, subtype) -> assertThat(mapper.readValue("{\"kind\": \"" + id + "\"}", Shape.class))
                .as("the mapper reads %s", id).isInstanceOf(subtype));
    }

    /** Each subtype pins the discriminator property to its own ids, so a {@code oneOf} of the subtypes is disjoint. */
    @Test
    void eachSubtypePinsItsTypeIds() {
        final Map<String, Schema> models = resolve(Shape.class);

        final Schema<?> circle = ownMembers(models.get("Circle"));
        assertThat(circle.getProperties().get("kind").getEnum()).containsExactly("circle", "round");
        assertThat(circle.getRequired()).contains("kind");
        assertThat(ownMembers(models.get("Square")).getProperties().get("kind").getEnum()).containsExactly("sq");
    }

    private static Schema<?> ownMembers(Schema<?> subtype) {
        assertThat(subtype.getAllOf()).as("a subtype is published as allOf its base and its own members").isNotNull();
        return subtype.getAllOf().stream().filter(item -> item.get$ref() == null).findFirst().orElseThrow();
    }

    private static Map<String, Schema> resolve(Class<?> type) {
        final ModelConverters converters = new ModelConverters(true);
        converters.addConverter(new WireFormatModelConverter(new JsonMapperConfiguration().jsonMapper()));
        return converters.readAll(new AnnotatedType(type));
    }

    record NodeHolder(
            JsonNode free,
            @io.swagger.v3.oas.annotations.media.Schema(types = "integer", format = "int64") JsonNode count,
            @io.swagger.v3.oas.annotations.media.Schema(types = {"object", "null"}) JsonNode maybe) {
    }

    enum Plain { FIRST_VALUE, SECOND_VALUE }

    enum Pinned {
        ONE("One"), TWO("Two");

        private final String token;

        Pinned(String token) {
            this.token = token;
        }

        @JsonValue
        String token() {
            return token;
        }
    }

    record EnumHolder(Plain plain, Pinned pinned) {
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = Circle.class, name = "circle", names = "round"),
        @JsonSubTypes.Type(Square.class),
        @JsonSubTypes.Type(Triangle.class),
        @JsonSubTypes.Type(Polygon.class)
    })
    sealed interface Shape permits Circle, Square, Triangle, Polygon {
    }

    @JsonSubTypes(@JsonSubTypes.Type(value = Pentagon.class, name = "penta"))
    sealed interface Polygon extends Shape permits Pentagon {
    }

    record Pentagon(Double side) implements Polygon {
    }

    record Circle(Double radius) implements Shape {
    }

    @JsonTypeName("sq")
    record Square(Double side) implements Shape {
    }

    record Triangle(Double base) implements Shape {
    }
}
