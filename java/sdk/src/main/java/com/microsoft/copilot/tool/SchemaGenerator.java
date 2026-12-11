/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot.tool;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;

import com.microsoft.copilot.CopilotExperimental;

/**
 * Compile-time utility that maps {@code javax.lang.model} types to JSON Schema
 * represented as Java source code literals ({@code Map.of(...)} expressions).
 *
 * <p>
 * This class is invoked by the annotation processor and operates exclusively
 * with the {@code javax.lang.model} API. It does NOT use
 * {@code java.lang.reflect}.
 *
 * @since 1.0.2
 */
@CopilotExperimental
public class SchemaGenerator {
    private final boolean closedObjects;
    private final Set<String> expandingResponseTypes = new HashSet<>();

    /** Creates a schema generator for custom tools. */
    public SchemaGenerator() {
        this(false);
    }

    SchemaGenerator(boolean closedObjects) {
        this.closedObjects = closedObjects;
    }

    /**
     * Given a {@link TypeMirror} from the annotation processing environment,
     * returns a {@code String} containing Java source code for a {@code Map}
     * literal representing the JSON Schema of that type.
     *
     * @param type
     *            the type to generate schema for
     * @param typeUtils
     *            the {@link Types} utility from the processing environment
     * @param elementUtils
     *            the {@link Elements} utility from the processing environment
     * @return a Java source code string representing the JSON Schema
     */
    public String generateSchemaSource(TypeMirror type, Types typeUtils, Elements elementUtils) {
        return generateSchema(type, typeUtils, elementUtils);
    }

    /**
     * Generates the full "parameters" schema source for a method's parameters.
     * Produces a
     * {@code Map.of("type", "object", "properties", Map.of(...), "required", List.of(...))}.
     *
     * @param parameters
     *            the method parameters to generate schema for
     * @param typeUtils
     *            the {@link Types} utility from the processing environment
     * @param elementUtils
     *            the {@link Elements} utility from the processing environment
     * @return a Java source code string representing the parameters JSON Schema
     */
    public String generateParametersSchemaSource(List<? extends VariableElement> parameters, Types typeUtils,
            Elements elementUtils) {
        if (parameters.isEmpty()) {
            return "Map.of(\"type\", \"object\", \"properties\", Map.of(), \"required\", List.of())";
        }

        List<String> propertyEntries = new ArrayList<>();
        List<String> requiredNames = new ArrayList<>();

        for (VariableElement param : parameters) {
            String paramName = param.getSimpleName().toString();
            TypeMirror paramType = param.asType();

            boolean isOptional = isOptionalType(paramType);
            String schema;
            if (isOptional) {
                schema = generateSchema(unwrapOptional(paramType, typeUtils), typeUtils, elementUtils);
            } else {
                schema = generateSchema(paramType, typeUtils, elementUtils);
            }

            propertyEntries.add("Map.entry(\"" + paramName + "\", " + schema + ")");

            if (!isOptional) {
                CopilotToolParam paramAnnotation = param.getAnnotation(CopilotToolParam.class);
                if (paramAnnotation == null || paramAnnotation.required()) {
                    requiredNames.add("\"" + paramName + "\"");
                }
            }
        }

        String properties = "Map.ofEntries(" + String.join(", ", propertyEntries) + ")";
        String required = "List.of(" + String.join(", ", requiredNames) + ")";

        return objectSchema(properties, required);
    }

    private String generateSchema(TypeMirror type, Types typeUtils, Elements elementUtils) {
        // Handle primitive types
        if (type.getKind().isPrimitive()) {
            return generatePrimitiveSchema(type.getKind());
        }

        // Handle array types
        if (type.getKind() == TypeKind.ARRAY) {
            ArrayType arrayType = (ArrayType) type;
            TypeMirror componentType = arrayType.getComponentType();
            String itemsSchema = generateSchema(componentType, typeUtils, elementUtils);
            return "Map.of(\"type\", \"array\", \"items\", " + itemsSchema + ")";
        }

        // Handle declared types (classes, interfaces, enums, records)
        if (type.getKind() == TypeKind.DECLARED) {
            if (closedObjects) {
                String name = type.toString();
                if (!expandingResponseTypes.add(name)) {
                    throw new IllegalArgumentException(
                            "Recursive response types require an explicit JSON Schema: " + name);
                }
                try {
                    return generateDeclaredTypeSchema((DeclaredType) type, typeUtils, elementUtils);
                } finally {
                    expandingResponseTypes.remove(name);
                }
            }
            return generateDeclaredTypeSchema((DeclaredType) type, typeUtils, elementUtils);
        }

        // Fallback: any
        return "Map.of()";
    }

    private String generatePrimitiveSchema(TypeKind kind) {
        switch (kind) {
            case INT :
            case LONG :
            case BYTE :
            case SHORT :
                return "Map.of(\"type\", \"integer\")";
            case DOUBLE :
            case FLOAT :
                return "Map.of(\"type\", \"number\")";
            case BOOLEAN :
                return "Map.of(\"type\", \"boolean\")";
            case CHAR :
                return "Map.of(\"type\", \"string\")";
            default :
                return "Map.of()";
        }
    }

    private String generateDeclaredTypeSchema(DeclaredType type, Types typeUtils, Elements elementUtils) {
        TypeElement typeElement = (TypeElement) type.asElement();
        String qualifiedName = typeElement.getQualifiedName().toString();

        // String
        if ("java.lang.String".equals(qualifiedName)) {
            return "Map.of(\"type\", \"string\")";
        }

        // Boxed primitives
        if ("java.lang.Integer".equals(qualifiedName) || "java.lang.Long".equals(qualifiedName)
                || "java.lang.Byte".equals(qualifiedName) || "java.lang.Short".equals(qualifiedName)) {
            return "Map.of(\"type\", \"integer\")";
        }
        if ("java.lang.Double".equals(qualifiedName) || "java.lang.Float".equals(qualifiedName)) {
            return "Map.of(\"type\", \"number\")";
        }
        if ("java.lang.Boolean".equals(qualifiedName)) {
            return "Map.of(\"type\", \"boolean\")";
        }
        if ("java.lang.Character".equals(qualifiedName)) {
            return "Map.of(\"type\", \"string\")";
        }

        // UUID
        if ("java.util.UUID".equals(qualifiedName)) {
            return "Map.of(\"type\", \"string\", \"format\", \"uuid\")";
        }

        // Date-time types (ISO-8601 format hints for the model)
        if ("java.time.OffsetDateTime".equals(qualifiedName) || "java.time.LocalDateTime".equals(qualifiedName)
                || "java.time.Instant".equals(qualifiedName) || "java.time.ZonedDateTime".equals(qualifiedName)) {
            return "Map.of(\"type\", \"string\", \"format\", \"date-time\")";
        }
        if ("java.time.LocalDate".equals(qualifiedName)) {
            return "Map.of(\"type\", \"string\", \"format\", \"date\")";
        }
        if ("java.time.LocalTime".equals(qualifiedName)) {
            return "Map.of(\"type\", \"string\", \"format\", \"time\")";
        }

        // JsonNode (any)
        if ("com.fasterxml.jackson.databind.JsonNode".equals(qualifiedName)) {
            return "Map.of()";
        }

        // Object (any)
        if ("java.lang.Object".equals(qualifiedName)) {
            return "Map.of()";
        }

        // Optional types
        if ("java.util.Optional".equals(qualifiedName)) {
            List<? extends TypeMirror> typeArgs = type.getTypeArguments();
            if (!typeArgs.isEmpty()) {
                return generateSchema(typeArgs.get(0), typeUtils, elementUtils);
            }
            return "Map.of()";
        }
        if ("java.util.OptionalInt".equals(qualifiedName)) {
            return "Map.of(\"type\", \"integer\")";
        }
        if ("java.util.OptionalDouble".equals(qualifiedName)) {
            return "Map.of(\"type\", \"number\")";
        }
        if ("java.util.OptionalLong".equals(qualifiedName)) {
            return "Map.of(\"type\", \"integer\")";
        }

        // List / Collection
        if (isCollectionType(qualifiedName)) {
            List<? extends TypeMirror> typeArgs = type.getTypeArguments();
            if (!typeArgs.isEmpty()) {
                String itemsSchema = generateSchema(typeArgs.get(0), typeUtils, elementUtils);
                return "Map.of(\"type\", \"array\", \"items\", " + itemsSchema + ")";
            }
            return "Map.of(\"type\", \"array\")";
        }

        // Map<String, V>
        if (isMapType(qualifiedName)) {
            List<? extends TypeMirror> typeArgs = type.getTypeArguments();
            if (typeArgs.size() == 2) {
                TypeMirror valueType = typeArgs.get(1);
                if (valueType.getKind() == TypeKind.DECLARED) {
                    TypeElement valueElement = (TypeElement) ((DeclaredType) valueType).asElement();
                    String valueQName = valueElement.getQualifiedName().toString();
                    if ("java.lang.Object".equals(valueQName)) {
                        return "Map.of(\"type\", \"object\")";
                    }
                }
                String valueSchema = generateSchema(valueType, typeUtils, elementUtils);
                return "Map.of(\"type\", \"object\", \"additionalProperties\", " + valueSchema + ")";
            }
            return "Map.of(\"type\", \"object\")";
        }

        // Enum types
        if (typeElement.getKind() == ElementKind.ENUM) {
            List<String> constants = typeElement.getEnclosedElements().stream()
                    .filter(e -> e.getKind() == ElementKind.ENUM_CONSTANT)
                    .map(e -> "\"" + e.getSimpleName().toString() + "\"").collect(Collectors.toList());
            return "Map.of(\"type\", \"string\", \"enum\", List.of(" + String.join(", ", constants) + "))";
        }

        // Record types
        if (typeElement.getKind() == ElementKind.RECORD) {
            return generateRecordSchema(typeElement, typeUtils, elementUtils);
        }

        // POJO / class types — treat as object with fields
        if (typeElement.getKind() == ElementKind.CLASS) {
            return generateClassSchema(typeElement, typeUtils, elementUtils);
        }

        // Sealed interfaces — oneOf via permitted subclasses
        if (typeElement.getKind() == ElementKind.INTERFACE) {
            return generateSealedSchema(typeElement, typeUtils, elementUtils);
        }

        return "Map.of()";
    }

    private String generateRecordSchema(TypeElement typeElement, Types typeUtils, Elements elementUtils) {
        List<String> propertyEntries = new ArrayList<>();
        List<String> requiredNames = new ArrayList<>();

        for (Element enclosed : typeElement.getEnclosedElements()) {
            if (enclosed.getKind() == ElementKind.RECORD_COMPONENT) {
                RecordComponentElement component = (RecordComponentElement) enclosed;
                String name = component.getSimpleName().toString();
                TypeMirror componentType = component.asType();

                boolean isOptional = isOptionalType(componentType);
                String schema;
                if (isOptional) {
                    schema = generateSchema(unwrapOptional(componentType, typeUtils), typeUtils, elementUtils);
                } else {
                    schema = generateSchema(componentType, typeUtils, elementUtils);
                    requiredNames.add("\"" + name + "\"");
                }

                propertyEntries.add("Map.entry(\"" + name + "\", " + schema + ")");
            }
        }

        String properties = "Map.ofEntries(" + String.join(", ", propertyEntries) + ")";
        String required = "List.of(" + String.join(", ", requiredNames) + ")";

        return objectSchema(properties, required);
    }

    private String generateClassSchema(TypeElement typeElement, Types typeUtils, Elements elementUtils) {
        List<String> propertyEntries = new ArrayList<>();
        List<String> requiredNames = new ArrayList<>();

        for (VariableElement field : instanceFields(typeElement)) {
            String name = field.getSimpleName().toString();
            TypeMirror fieldType = field.asType();

            boolean isOptional = isOptionalType(fieldType);
            String schema;
            if (isOptional) {
                schema = generateSchema(unwrapOptional(fieldType, typeUtils), typeUtils, elementUtils);
            } else {
                schema = generateSchema(fieldType, typeUtils, elementUtils);
                requiredNames.add("\"" + name + "\"");
            }

            propertyEntries.add("Map.entry(\"" + name + "\", " + schema + ")");
        }

        if (propertyEntries.isEmpty()) {
            return closedObjects ? objectSchema("Map.of()", "List.of()") : "Map.of(\"type\", \"object\")";
        }

        String properties = "Map.ofEntries(" + String.join(", ", propertyEntries) + ")";
        String required = "List.of(" + String.join(", ", requiredNames) + ")";

        return objectSchema(properties, required);
    }

    /**
     * Returns the non-static fields of a class including inherited ones, in the
     * order Jackson binds them: superclass fields first, and a field hides a
     * same-named superclass field. Platform ({@code java.*}) superclasses
     * contribute no fields. Inherited fields marked ignored or read-only are
     * excluded. Other inherited fields are included if public and non-transient,
     * exposed by a public getter or a setter of any visibility (including default
     * interface methods), or explicitly annotated with {@code @JsonProperty}. The
     * class's own fields are all included.
     */
    private static Collection<VariableElement> instanceFields(TypeElement typeElement) {
        List<TypeElement> hierarchy = new ArrayList<>();
        for (TypeElement current = typeElement; current != null; current = userSuperclass(current)) {
            hierarchy.add(0, current);
        }
        Set<TypeElement> accessorTypes = new LinkedHashSet<>();
        for (TypeElement type : hierarchy) {
            addWithInterfaces(type, accessorTypes);
        }
        Set<String> accessorProperties = new HashSet<>();
        for (TypeElement type : accessorTypes) {
            for (Element enclosed : type.getEnclosedElements()) {
                if (enclosed.getKind() == ElementKind.METHOD && !enclosed.getModifiers().contains(Modifier.STATIC)) {
                    addJacksonAccessor((ExecutableElement) enclosed, accessorProperties);
                }
            }
        }
        Map<String, VariableElement> fields = new LinkedHashMap<>();
        for (TypeElement type : hierarchy) {
            for (Element enclosed : type.getEnclosedElements()) {
                if (enclosed.getKind() != ElementKind.FIELD || enclosed.getModifiers().contains(Modifier.STATIC)) {
                    continue;
                }
                VariableElement field = (VariableElement) enclosed;
                String name = field.getSimpleName().toString();
                if (type == typeElement || bindableInheritedField(field, accessorProperties)) {
                    fields.put(name, field);
                } else {
                    // A skipped field still hides a same-named superclass field
                    fields.remove(name);
                }
            }
        }
        return fields.values();
    }

    private static void addWithInterfaces(TypeElement type, Set<TypeElement> types) {
        if (!types.add(type)) {
            return;
        }
        for (TypeMirror implemented : type.getInterfaces()) {
            if (implemented.getKind() == TypeKind.DECLARED) {
                addWithInterfaces((TypeElement) ((DeclaredType) implemented).asElement(), types);
            }
        }
    }

    /**
     * Records the property name Jackson's default naming derives from a getter or
     * setter: the prefix is dropped and the leading run of upper-case letters is
     * lower-cased, so {@code getURL} names {@code url}. An is-getter counts only
     * when it returns {@code boolean} or {@code Boolean}; the schema has no boolean
     * mapping for {@code AtomicBoolean}, so such a field stays out.
     */
    private static void addJacksonAccessor(ExecutableElement method, Set<String> properties) {
        String name = method.getSimpleName().toString();
        int parameters = method.getParameters().size();
        boolean isPublic = method.getModifiers().contains(Modifier.PUBLIC);
        TypeMirror returnType = method.getReturnType();
        String property = null;
        if (parameters == 1 && name.startsWith("set")) {
            property = jacksonPropertyName(name, 3);
        } else if (parameters == 0 && isPublic && name.startsWith("get") && returnType.getKind() != TypeKind.VOID) {
            property = jacksonPropertyName(name, 3);
        } else if (parameters == 0 && isPublic && name.startsWith("is") && isBooleanType(returnType)) {
            property = jacksonPropertyName(name, 2);
        }
        if (property != null) {
            properties.add(property);
        }
    }

    private static String jacksonPropertyName(String accessor, int offset) {
        if (accessor.length() == offset) {
            return null;
        }
        StringBuilder name = new StringBuilder(accessor.length() - offset);
        int i = offset;
        while (i < accessor.length() && Character.isUpperCase(accessor.charAt(i))) {
            name.append(Character.toLowerCase(accessor.charAt(i)));
            i++;
        }
        return name.append(accessor, i, accessor.length()).toString();
    }

    private static boolean isBooleanType(TypeMirror type) {
        if (type.getKind() == TypeKind.BOOLEAN) {
            return true;
        }
        if (type.getKind() != TypeKind.DECLARED) {
            return false;
        }
        return "java.lang.Boolean"
                .equals(((TypeElement) ((DeclaredType) type).asElement()).getQualifiedName().toString());
    }

    private static boolean bindableInheritedField(VariableElement field, Set<String> properties) {
        if (hasJsonIgnore(field)) {
            return false;
        }
        for (AnnotationMirror annotation : field.getAnnotationMirrors()) {
            TypeElement annotationType = (TypeElement) annotation.getAnnotationType().asElement();
            if ("com.fasterxml.jackson.annotation.JsonProperty".equals(annotationType.getQualifiedName().toString())) {
                return annotation.getElementValues().entrySet().stream()
                        .noneMatch(entry -> "access".contentEquals(entry.getKey().getSimpleName())
                                && "READ_ONLY".equals(String.valueOf(entry.getValue().getValue())));
            }
        }
        return (field.getModifiers().contains(Modifier.PUBLIC) && !field.getModifiers().contains(Modifier.TRANSIENT))
                || properties.contains(field.getSimpleName().toString());
    }

    /**
     * Whether the field carries {@code @JsonIgnore} that is in effect: Jackson
     * skips it unless written as {@code @JsonIgnore(false)}.
     */
    private static boolean hasJsonIgnore(VariableElement field) {
        for (AnnotationMirror annotation : field.getAnnotationMirrors()) {
            TypeElement annotationType = (TypeElement) annotation.getAnnotationType().asElement();
            if ("com.fasterxml.jackson.annotation.JsonIgnore".equals(annotationType.getQualifiedName().toString())) {
                return annotation.getElementValues().values().stream()
                        .noneMatch(value -> Boolean.FALSE.equals(value.getValue()));
            }
        }
        return false;
    }

    private static TypeElement userSuperclass(TypeElement typeElement) {
        TypeMirror superclass = typeElement.getSuperclass();
        if (superclass.getKind() != TypeKind.DECLARED) {
            return null;
        }
        TypeElement superElement = (TypeElement) ((DeclaredType) superclass).asElement();
        return superElement.getQualifiedName().toString().startsWith("java.") ? null : superElement;
    }

    private String objectSchema(String properties, String required) {
        return "Map.of(\"type\", \"object\", \"properties\", " + properties + ", \"required\", " + required
                + (closedObjects ? ", \"additionalProperties\", false" : "") + ")";
    }

    private String generateSealedSchema(TypeElement typeElement, Types typeUtils, Elements elementUtils) {
        List<? extends TypeMirror> permittedSubclasses = typeElement.getPermittedSubclasses();
        if (permittedSubclasses != null && !permittedSubclasses.isEmpty()) {
            List<String> schemas = permittedSubclasses.stream().map(sub -> generateSchema(sub, typeUtils, elementUtils))
                    .collect(Collectors.toList());
            return "Map.of(\"oneOf\", List.of(" + String.join(", ", schemas) + "))";
        }
        return "Map.of(\"type\", \"object\")";
    }

    private boolean isOptionalType(TypeMirror type) {
        if (type.getKind() != TypeKind.DECLARED) {
            return false;
        }
        DeclaredType declaredType = (DeclaredType) type;
        TypeElement element = (TypeElement) declaredType.asElement();
        String name = element.getQualifiedName().toString();
        return "java.util.Optional".equals(name) || "java.util.OptionalInt".equals(name)
                || "java.util.OptionalDouble".equals(name) || "java.util.OptionalLong".equals(name);
    }

    private TypeMirror unwrapOptional(TypeMirror type, Types typeUtils) {
        if (type.getKind() != TypeKind.DECLARED) {
            return type;
        }
        DeclaredType declaredType = (DeclaredType) type;
        TypeElement element = (TypeElement) declaredType.asElement();
        String name = element.getQualifiedName().toString();

        if ("java.util.Optional".equals(name)) {
            List<? extends TypeMirror> typeArgs = declaredType.getTypeArguments();
            if (!typeArgs.isEmpty()) {
                return typeArgs.get(0);
            }
        }
        if ("java.util.OptionalInt".equals(name)) {
            return typeUtils.getPrimitiveType(TypeKind.INT);
        }
        if ("java.util.OptionalDouble".equals(name)) {
            return typeUtils.getPrimitiveType(TypeKind.DOUBLE);
        }
        if ("java.util.OptionalLong".equals(name)) {
            return typeUtils.getPrimitiveType(TypeKind.LONG);
        }
        return type;
    }

    private boolean isCollectionType(String qualifiedName) {
        return "java.util.List".equals(qualifiedName) || "java.util.Collection".equals(qualifiedName)
                || "java.util.Set".equals(qualifiedName);
    }

    private boolean isMapType(String qualifiedName) {
        return "java.util.Map".equals(qualifiedName);
    }
}
