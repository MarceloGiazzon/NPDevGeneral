package com.finalexec.privacy;

import com.npdev.dsl.v1.compiled.CompiledAggregate;
import com.npdev.dsl.v1.compiled.CompiledAggregateCollection;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledDomainType;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledFieldAccess;
import com.npdev.dsl.v1.compiled.CompiledIndex;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.concepts.UserScopedExpressions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What one compiled model says about personal data: which values, which records belong together. */
final class PrivacyModel {

    static final String IDENTITY_PACK = "identity";

    /** {@code owner == $user.id} and its mirror: the field holds a username. */
    private static final Pattern COMPARED_TO_USER = Pattern.compile(
            "(?<![.$\\w])([A-Za-z_]\\w*)\\s*[=!]=\\s*\\$user\\.(?:id|actorId)\\b"
                    + "|\\$user\\.(?:id|actorId)\\b\\s*[=!]=\\s*([A-Za-z_]\\w*)(?![\\w.(])");

    private final CompiledModel model;
    private final Map<String, CompiledConcept> byName = new LinkedHashMap<>();

    PrivacyModel(CompiledModel model) {
        this.model = model;
        for (CompiledConcept concept : model.getConcepts()) {
            byName.put(lower(concept.getName()), concept);
        }
    }

    CompiledModel compiled() {
        return model;
    }

    Collection<CompiledConcept> concepts() {
        return model.getConcepts();
    }

    CompiledConcept concept(String name) {
        return byName.get(lower(name));
    }

    /** A concept of the built-in identity pack by its own name, or null when the app has no such pack. */
    CompiledConcept builtIn(String simpleName) {
        for (CompiledConcept concept : model.getConcepts()) {
            if (isPack(concept, IDENTITY_PACK) && simpleName(concept).equalsIgnoreCase(simpleName)) {
                return concept;
            }
        }
        return null;
    }

    static boolean isPack(CompiledConcept concept, String packId) {
        return concept.getOrigin() != null && packId.equalsIgnoreCase(concept.getOrigin().packId());
    }

    static String simpleName(CompiledConcept concept) {
        String name = concept.getName();
        int at = name.lastIndexOf("::");
        return at < 0 ? name : name.substring(at + 2);
    }

    static CompiledField field(CompiledConcept concept, String name) {
        for (CompiledField field : concept.getFields()) {
            if (field.getName().equalsIgnoreCase(name)) {
                return field;
            }
        }
        return null;
    }

    static boolean isReference(CompiledField field) {
        return "reference".equalsIgnoreCase(field.getDslType())
                || (field.getReferenceTarget() != null && !field.getReferenceTarget().isBlank());
    }

    static boolean isMultiple(CompiledField field) {
        return field.getReferenceSemantics() != null && field.getReferenceSemantics().isMultiple();
    }

    static boolean pointsAt(CompiledField field, CompiledConcept target) {
        if (!isReference(field) || isMultiple(field)) {
            return false;
        }
        String name = field.getReferenceTarget();
        if ((name == null || name.isBlank()) && field.getReferenceSemantics() != null) {
            name = field.getReferenceSemantics().getTarget();
        }
        return name != null && name.equalsIgnoreCase(target.getName());
    }

    static List<CompiledField> personalValues(CompiledConcept concept) {
        return concept.getFields().stream().filter(f -> f.isPersonal() && !isReference(f)).toList();
    }

    static CompiledField personalReference(CompiledConcept concept) {
        return concept.getFields().stream().filter(f -> f.isPersonal() && isReference(f)).findFirst().orElse(null);
    }

    /**
     * True when some concept's personal reference points at {@code target}: a record of it can be the picked person
     * even with no personal field of its own. Twin of the generator's {@code BusinessUiEmitter.isAnonymisable}.
     */
    boolean pointedAtByPersonalReference(CompiledConcept target) {
        return concepts().stream().map(PrivacyModel::personalReference)
                .anyMatch(field -> field != null && pointsAt(field, target));
    }

    /** Effective type in lower case: a domain type answers with its base type. */
    String type(CompiledField field) {
        String domain = field.getDomainType();
        if (domain != null && !domain.isBlank()) {
            for (CompiledDomainType type : model.getDomainTypes()) {
                if (type != null && domain.equalsIgnoreCase(type.getName())) {
                    return lower(type.getBaseType());
                }
            }
        }
        return lower(field.getDslType());
    }

    static boolean unique(CompiledConcept concept, CompiledField field) {
        if (field.isUnique()) {
            return true;
        }
        String name = field.getName();
        for (CompiledIndex index : concept.getIndexes()) {
            if (index.isUnique() && index.getFields().stream().anyMatch(name::equalsIgnoreCase)) {
                return true;
            }
        }
        for (CompiledInvariant invariant : concept.getInvariants()) {
            if ("unique".equalsIgnoreCase(invariant.getType()) && invariant.getFields() != null
                    && invariant.getFields().stream().anyMatch(name::equalsIgnoreCase)) {
                return true;
            }
        }
        return false;
    }

    static Integer maxLength(CompiledField field) {
        return field.getSchema() == null ? null : field.getSchema().getMaxLength();
    }

    /** The column a reference holds: the target's anchor when it declares {@code via}, its id otherwise. */
    static String viaField(CompiledField reference) {
        String via = reference.getReferenceSemantics() == null ? null : reference.getReferenceSemantics().getVia();
        return via == null || via.isBlank() || "id".equalsIgnoreCase(via) ? null : via;
    }

    /** The owned child collections of the aggregate whose root is {@code concept}. */
    List<CompiledAggregateCollection> ownedCollections(CompiledConcept concept) {
        List<CompiledAggregateCollection> out = new ArrayList<>();
        for (CompiledAggregate aggregate : model.getAggregates()) {
            if (aggregate.root() != null && aggregate.root().equalsIgnoreCase(concept.getName())) {
                out.addAll(owned(aggregate.collections()));
            }
        }
        return out;
    }

    static List<CompiledAggregateCollection> owned(List<CompiledAggregateCollection> collections) {
        return collections == null ? List.of() : collections.stream()
                .filter(c -> !"referenced".equalsIgnoreCase(c.ownership()))
                .toList();
    }

    /** Fields the platform fills with the signed-in username, or compares with it: they name a login. */
    static Set<String> usernameFields(CompiledConcept concept) {
        Set<String> names = new LinkedHashSet<>();
        CompiledConceptAccess access = concept.getAccess();
        if (access != null) {
            collect(concept, access.getRead(), names);
            collect(concept, access.getWrite(), names);
            collect(concept, access.getDelete(), names);
        }
        for (CompiledField field : concept.getFields()) {
            if (isReference(field) || field.isId()) {
                continue;
            }
            String expression = field.getSchema() == null ? null : field.getSchema().getDefaultExpression();
            if (expression != null && UserScopedExpressions.referencesUser(expression)
                    && (expression.contains("$user.id") || expression.contains("$user.actorId"))) {
                names.add(field.getName());
            }
            CompiledFieldAccess fieldAccess = field.getAccess();
            if (fieldAccess != null) {
                collect(concept, fieldAccess.getRead(), names);
                collect(concept, fieldAccess.getWrite(), names);
            }
        }
        return names;
    }

    private static void collect(CompiledConcept concept, String expression, Set<String> names) {
        if (expression == null) {
            return;
        }
        Matcher matcher = COMPARED_TO_USER.matcher(expression);
        while (matcher.find()) {
            CompiledField field = field(concept, matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
            if (field != null && !field.isId() && !isReference(field)) {
                names.add(field.getName());
            }
        }
    }

    static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
