package com.epam.aidial.analytics.web.openapi;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.Discriminator;
import io.swagger.v3.oas.models.media.JsonSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The part of the wire-format corrections that needs the whole document: springdoc builds these schemas above every
 * model converter, so {@link WireFormatModelConverter} never sees them.
 *
 * <ul>
 *   <li><b>Inline polymorphic members.</b> springdoc publishes a member of a polymorphic type as a {@code oneOf} of the
 *       subtypes, with no discriminator. Such a {@code oneOf} whose references are exactly the mapped subtypes of a
 *       component's discriminator is given that discriminator.</li>
 *   <li><b>Nullable references.</b> Under OpenAPI 3.1 swagger-core publishes a reference member that declares
 *       {@code nullable} as the reference with a sibling {@code type: null}, which admits only {@code null}. It is
 *       published as {@code oneOf} the reference and {@code null}.</li>
 *   <li><b>Free-form objects.</b> A {@code JsonNode} member or body declared {@code object} is published as an object
 *       with no members, which a generator reads as an object that may hold none. An object schema that names no
 *       members, no {@code additionalProperties} and no composition is given {@code additionalProperties: true}.
 *       swagger-core sets a member's {@code additionalProperties} from its annotation after every model converter has
 *       run, so this cannot be done in {@link WireFormatModelConverter}.</li>
 * </ul>
 *
 * <p>See {@code openspec/specs/openapi-document/spec.md}.
 */
@Component
public class WireFormatDocumentCustomizer implements OpenApiCustomizer {

    private static final String NULL = "null";
    private static final String OBJECT = "object";

    @Override
    public void customise(OpenAPI openApi) {
        if (openApi.getComponents() == null || openApi.getComponents().getSchemas() == null) {
            return;
        }
        final Map<String, Schema> schemas = openApi.getComponents().getSchemas();
        final Map<Set<String>, Discriminator> bySubtypes = new HashMap<>();
        schemas.values().forEach(schema -> {
            final Discriminator discriminator = schema.getDiscriminator();
            if (discriminator != null && discriminator.getMapping() != null && !discriminator.getMapping().isEmpty()) {
                bySubtypes.put(new HashSet<>(discriminator.getMapping().values()), discriminator);
            }
        });
        final Visitor visitor = new Visitor(bySubtypes);
        schemas.replaceAll((name, schema) -> visitor.visit(schema));
        if (openApi.getPaths() != null) {
            for (final PathItem path : openApi.getPaths().values()) {
                visitParameters(path.getParameters(), visitor);
                for (final Operation operation : path.readOperations()) {
                    visitParameters(operation.getParameters(), visitor);
                    if (operation.getRequestBody() != null) {
                        visitContent(operation.getRequestBody().getContent(), visitor);
                    }
                    if (operation.getResponses() != null) {
                        for (final ApiResponse response : operation.getResponses().values()) {
                            visitContent(response.getContent(), visitor);
                        }
                    }
                }
            }
        }
    }

    private static void visitParameters(List<Parameter> parameters, Visitor visitor) {
        if (parameters != null) {
            parameters.forEach(parameter -> parameter.setSchema(visitor.visit(parameter.getSchema())));
        }
    }

    private static void visitContent(Content content, Visitor visitor) {
        if (content != null) {
            for (final MediaType media : content.values()) {
                media.setSchema(visitor.visit(media.getSchema()));
            }
        }
    }

    private record Visitor(Map<Set<String>, Discriminator> bySubtypes) {

        @SuppressWarnings({"unchecked", "rawtypes"})
        Schema visit(Schema schema) {
            if (schema == null) {
                return null;
            }
            if (schema.getProperties() != null) {
                ((Map<String, Schema>) schema.getProperties()).replaceAll((name, member) -> visit(member));
            }
            schema.setItems(visit(schema.getItems()));
            if (schema.getAdditionalProperties() instanceof Schema additional) {
                schema.setAdditionalProperties(visit(additional));
            }
            for (final List<Schema> composed : new List[] {schema.getAllOf(), schema.getOneOf(), schema.getAnyOf()}) {
                if (composed != null) {
                    composed.replaceAll(this::visit);
                }
            }
            if (schema.getOneOf() != null && schema.getDiscriminator() == null) {
                final Discriminator discriminator = bySubtypes.get(references((List<Schema>) schema.getOneOf()));
                if (discriminator != null) {
                    final Discriminator copy = new Discriminator().propertyName(discriminator.getPropertyName());
                    copy.setMapping(new LinkedHashMap<>(discriminator.getMapping()));
                    schema.setDiscriminator(copy);
                }
            }
            if (isFreeFormObject(schema)) {
                schema.setAdditionalProperties(true);
            }
            // A nullable union publishes a sibling `type: null`, which would admit null only: null joins the union instead.
            if (schema.getOneOf() != null && schema.getTypes() != null && Set.of(NULL).equals(schema.getTypes())) {
                schema.setTypes(null);
                schema.addOneOfItem(new JsonSchema().typesItem(NULL));
            }
            return schema.get$ref() != null && schema.getTypes() != null && schema.getTypes().contains(NULL)
                    ? nullableReference(schema) : schema;
        }

        /** An object schema that says nothing about its members: no properties, no additional or pattern properties, no composition. */
        private static boolean isFreeFormObject(Schema<?> schema) {
            final boolean object = OBJECT.equals(schema.getType()) || schema.getTypes() != null && schema.getTypes().contains(OBJECT);
            return object && schema.get$ref() == null
                    && (schema.getProperties() == null || schema.getProperties().isEmpty())
                    && schema.getAdditionalProperties() == null && schema.getPatternProperties() == null
                    && schema.getAllOf() == null && schema.getOneOf() == null && schema.getAnyOf() == null;
        }

        /** The references of a {@code oneOf}, or nothing when one of its members is not a reference. */
        private static Set<String> references(List<Schema> oneOf) {
            final Set<String> refs = new HashSet<>();
            for (final Schema member : oneOf) {
                if (member.get$ref() == null) {
                    return Set.of();
                }
                refs.add(member.get$ref());
            }
            return refs;
        }

        private static Schema<?> nullableReference(Schema<?> schema) {
            final JsonSchema nullable = new JsonSchema();
            nullable.setDescription(schema.getDescription());
            nullable.addOneOfItem(new JsonSchema().$ref(schema.get$ref()));
            nullable.addOneOfItem(new JsonSchema().typesItem(NULL));
            return nullable;
        }
    }
}
