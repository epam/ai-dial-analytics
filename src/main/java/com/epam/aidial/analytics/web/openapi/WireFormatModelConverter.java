package com.epam.aidial.analytics.web.openapi;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContext;
import io.swagger.v3.core.jackson.TypeNameResolver;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.media.Discriminator;
import io.swagger.v3.oas.models.media.JsonSchema;
import io.swagger.v3.oas.models.media.Schema;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.introspect.AnnotatedClass;
import tools.jackson.databind.introspect.AnnotatedClassResolver;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.NamedType;

import java.lang.annotation.Annotation;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Makes the published schemas say what the service's own {@link JsonMapper} reads and writes. springdoc resolves models
 * through swagger-core, which introspects with its own Jackson 2 mapper and so misses these things about this service:
 *
 * <ul>
 *   <li><b>Enum values.</b> The application mapper writes every enum in lower case ({@code WRITE_ENUMS_TO_LOWERCASE}) and
 *       reads any case. swagger-core publishes the constant name unless the enum carries {@code @JsonValue}. Each value of
 *       an enum resolved as a body property is replaced by what the application mapper writes for that constant, so an
 *       enum with its own {@code @JsonValue} keeps its token. Request parameters are left alone: Spring's converter binds
 *       them, not Jackson.</li>
 *   <li><b>Jackson 3 {@link JsonNode}.</b> swagger-core does not know {@code tools.jackson.databind.JsonNode}: without an
 *       annotation it publishes the node's bean getters as an object schema. A {@code JsonNode} member is published as
 *       any JSON value, narrowed to the {@code types} and {@code format} its {@code @Schema} declares.</li>
 *   <li><b>Discriminator mapping.</b> swagger-core takes the discriminator property from {@code @JsonTypeInfo} but not
 *       the values from {@code @JsonSubTypes}, so a generator falls back to schema names. The mapping is added from the
 *       type ids the application mapper reads, and each subtype pins its type-id property to its own ids.
 *       {@link WireFormatDocumentCustomizer} gives the same discriminator to the {@code oneOf} springdoc composes for a
 *       member of the base type.</li>
 * </ul>
 *
 * <p>See {@code openspec/specs/openapi-document/spec.md}.
 */
@Component
public class WireFormatModelConverter implements ModelConverter {

    private static final String SCHEMA_REF = "#/components/schemas/";

    private final JsonMapper jsonMapper;

    public WireFormatModelConverter(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    @Override
    public Schema resolve(AnnotatedType type, ModelConverterContext context, Iterator<ModelConverter> chain) {
        final Class<?> raw = Json.mapper().constructType(type.getType()).getRawClass();
        if (JsonNode.class.isAssignableFrom(raw)) {
            return anyValue(type.getCtxAnnotations());
        }
        final Schema<?> schema = chain.hasNext() ? chain.next().resolve(type, context, chain) : null;
        if (schema == null) {
            return null;
        }
        if (raw.isEnum() && type.getPropertyName() != null && schema.getEnum() != null) {
            writeEnumValues(raw, schema);
        }
        if (raw.isAnnotationPresent(JsonTypeInfo.class) && raw.getAnnotation(JsonTypeInfo.class).use() == JsonTypeInfo.Id.NAME) {
            final Discriminator wire = discriminator(raw);
            mapDiscriminator(model(schema, context), wire);
            pinTypeIds(wire, context);
        }
        return schema;
    }

    /**
     * Any JSON value, unless the member's {@code @Schema} names its {@code types}. Not {@code type}: under OpenAPI 3.1
     * swagger-core swaps a member whose {@code @Schema} declares {@code type} for {@code String} before any converter
     * sees it, so that member is always published as {@code string}.
     */
    private static Schema<?> anyValue(Annotation[] annotations) {
        final JsonSchema schema = new JsonSchema();
        final io.swagger.v3.oas.annotations.media.Schema declared = declaredSchema(annotations);
        if (declared != null) {
            if (declared.types().length > 0) {
                schema.setTypes(new LinkedHashSet<>(Arrays.asList(declared.types())));
            }
            if (!declared.format().isEmpty()) {
                schema.setFormat(declared.format());
            }
        }
        return schema;
    }

    private static io.swagger.v3.oas.annotations.media.Schema declaredSchema(Annotation[] annotations) {
        if (annotations != null) {
            for (final Annotation annotation : annotations) {
                if (annotation instanceof io.swagger.v3.oas.annotations.media.Schema declared) {
                    return declared;
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private void writeEnumValues(Class<?> enumClass, Schema<?> schema) {
        final List<Object> values = new ArrayList<>(schema.getEnum().size());
        for (final Object value : schema.getEnum()) {
            values.add(wireValue((Class<Enum<?>>) enumClass, value));
        }
        ((Schema<Object>) schema).setEnum(values);
    }

    /** What the application mapper writes for the constant swagger-core published under its name; other values as they are. */
    private Object wireValue(Class<Enum<?>> enumClass, Object published) {
        for (final Enum<?> constant : enumClass.getEnumConstants()) {
            if (constant.name().equals(published)) {
                final JsonNode written = jsonMapper.valueToTree(constant);
                return written.isString() ? written.asString() : published;
            }
        }
        return published;
    }

    /** The defined model behind a resolved schema, which is a {@code $ref} when the type was resolved as a reference. */
    private static Schema<?> model(Schema<?> schema, ModelConverterContext context) {
        final String ref = schema.get$ref();
        if (ref == null) {
            return schema;
        }
        return context.getDefinedModels().get(schemaName(ref));
    }

    private static String schemaName(String ref) {
        return ref.startsWith(SCHEMA_REF) ? ref.substring(SCHEMA_REF.length()) : ref;
    }

    /**
     * The discriminator the application mapper reads for a polymorphic base: its type-id property, and each type id it
     * accepts mapped to the subtype's schema. The ids come from the mapper's own subtype resolver, so a subtype's
     * {@code names}, its {@code @JsonTypeName} and the {@code @JsonSubTypes} of a subtype are counted as Jackson counts them.
     */
    private Discriminator discriminator(Class<?> base) {
        final JsonTypeInfo info = base.getAnnotation(JsonTypeInfo.class);
        final DeserializationConfig config = jsonMapper.deserializationConfig();
        final Discriminator discriminator = new Discriminator()
                .propertyName(info.property().isEmpty() ? info.use().getDefaultPropertyName() : info.property());
        final AnnotatedClass annotated = AnnotatedClassResolver.resolveWithoutSuperTypes(config, base);
        for (final NamedType subtype : config.getSubtypeResolver().collectAndResolveSubtypesByTypeId(config, annotated)) {
            final Class<?> cls = subtype.getType();
            if (cls.isInterface() || Modifier.isAbstract(cls.getModifiers()) || !base.isAssignableFrom(cls)) {
                continue;
            }
            discriminator.mapping(subtype.hasName() ? subtype.getName() : defaultTypeId(cls),
                    SCHEMA_REF + TypeNameResolver.std.nameForType(Json.mapper().constructType(cls)));
        }
        return discriminator;
    }

    /** The id Jackson reads for a subtype that names none: its class name after the package, nesting included. */
    private static String defaultTypeId(Class<?> cls) {
        final String name = cls.getName();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    /** Gives a component that carries a discriminator without a mapping the mapping Jackson reads. */
    private static void mapDiscriminator(Schema<?> model, Discriminator wire) {
        if (model == null || model.getDiscriminator() == null) {
            return;
        }
        final Discriminator discriminator = model.getDiscriminator();
        if (discriminator.getMapping() == null || discriminator.getMapping().isEmpty()) {
            discriminator.setMapping(wire.getMapping());
        }
    }

    /**
     * Pins each subtype's type-id property to the ids that select it, so the subtypes of a {@code oneOf} are disjoint for
     * a validator that ignores the discriminator. Only {@code type} is required of a subtype, so without the pin a body
     * such as {@code {"type": "field", "name": "x"}} matches several of them, and a {@code oneOf} must match exactly one.
     */
    private static void pinTypeIds(Discriminator wire, ModelConverterContext context) {
        if (wire.getMapping() == null) {
            return;
        }
        final Map<String, List<String>> idsBySchema = new LinkedHashMap<>();
        wire.getMapping().forEach((id, ref) -> idsBySchema.computeIfAbsent(schemaName(ref), name -> new ArrayList<>()).add(id));
        idsBySchema.forEach((name, ids) -> {
            final Schema<?> subtype = context.getDefinedModels().get(name);
            if (subtype == null) {
                return;
            }
            final Schema<?> own = ownMembers(subtype);
            final JsonSchema pinned = new JsonSchema();
            pinned.addType("string");
            pinned.setEnum(new ArrayList<>(ids));
            own.addProperty(wire.getPropertyName(), pinned);
            if (own.getRequired() == null || !own.getRequired().contains(wire.getPropertyName())) {
                own.addRequiredItem(wire.getPropertyName());
            }
        });
    }

    /** Where a subtype declares its own members: the {@code allOf} item that is no reference, added when it has none. */
    private static Schema<?> ownMembers(Schema<?> subtype) {
        if (subtype.getAllOf() == null) {
            return subtype;
        }
        for (final Schema<?> item : subtype.getAllOf()) {
            if (item.get$ref() == null) {
                return item;
            }
        }
        final JsonSchema own = new JsonSchema();
        own.addType("object");
        subtype.addAllOfItem(own);
        return own;
    }
}
