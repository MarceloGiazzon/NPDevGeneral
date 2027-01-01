package com.npdev.kernel.i18n;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledEnumOption;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledSettings;
import com.npdev.dsl.v1.compiled.DisplayLabels;
import com.npdev.dsl.v1.compiled.PlatformStrings;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The sentence a person reads when a rule refuses a write: the fields by their labels, in their language, never the
 * expression. The expression and the code stay in the refusal's details for tools. The texts are
 * {@link PlatformStrings} ids ({@code server.rule.*}), English and Portuguese.
 */
public final class RuleRefusalText {

    private static final Pattern NOT_A_FIELD = Pattern.compile("'(?:\\\\.|[^'\\\\])*'|\"(?:\\\\.|[^\"\\\\])*\"|\\$[A-Za-z_][\\w.]*");
    private static final Pattern PATH = Pattern.compile("[A-Za-z_]\\w*(?:\\.[A-Za-z_]\\w*)*");
    private static final Set<String> RECORD_PREFIXES = Set.of("payload", "record", "input", "entity", "this", "state", "self");

    private RuleRefusalText() {
    }

    /** The concept's own fields {@code expression} reads, in the order it names them. */
    public static List<String> fieldsNamedBy(CompiledConcept concept, String expression) {
        if (concept == null || expression == null) {
            return List.of();
        }
        Set<String> found = new LinkedHashSet<>();
        Matcher paths = PATH.matcher(NOT_A_FIELD.matcher(expression).replaceAll(" "));
        while (paths.find()) {
            String[] segments = paths.group().split("\\.");
            // "address.city" reads the field "address"; "record.quantity" reads "quantity".
            String name = segments.length > 1 && RECORD_PREFIXES.contains(segments[0]) ? segments[1] : segments[0];
            CompiledField field = field(concept, name);
            if (field != null && !field.isId()) {
                found.add(field.getName());
            }
        }
        return new ArrayList<>(found);
    }

    /** A rule refused the values. */
    public static String refused(CompiledSettings settings, CompiledConcept concept, Collection<String> fields, String locale) {
        String language = language(settings, locale);
        return fields == null || fields.isEmpty()
                ? text(language, "server.rule.refused")
                : text(language, "server.rule.refusedFields").replace("{fields}", labels(concept, fields, language));
    }

    /** {@code conflicts()} refused: what {@code fields} hold is taken by an overlapping record. */
    public static String alreadyReserved(CompiledSettings settings, CompiledConcept concept, Collection<String> fields,
                                         String locale) {
        String language = language(settings, locale);
        return text(language, "server.rule.reserved").replace("{fields}", labels(concept, fields, language));
    }

    /** A rule of the record a child feeds (through a rollup) refused the child's change. */
    public static String parentRefused(CompiledSettings settings, CompiledConcept parent, Collection<String> fields,
                                       String locale) {
        String language = language(settings, locale);
        boolean named = fields != null && !fields.isEmpty();
        String sentence = text(language, named ? "server.rule.parentFields" : "server.rule.parent")
                .replace("{parent}", DisplayLabels.humanize(parent.getName()));
        return named ? sentence.replace("{fields}", labels(parent, fields, language)) : sentence;
    }

    /** A rule refused a change of status. */
    public static String changeRefused(CompiledSettings settings, CompiledConcept concept, String statusField,
                                       String from, String to, Collection<String> fields, String locale) {
        String language = language(settings, locale);
        boolean named = fields != null && !fields.isEmpty();
        String sentence = text(language, named ? "server.rule.changeFields" : "server.rule.change")
                .replace("{from}", option(concept, statusField, from, language))
                .replace("{to}", option(concept, statusField, to, language));
        return named ? sentence.replace("{fields}", labels(concept, fields, language)) : sentence;
    }

    /** A new record was asked to start somewhere else than its lifecycle starts. */
    public static String createRefused(CompiledSettings settings, CompiledConcept concept, String statusField,
                                       String initial, String asked, String locale) {
        String language = language(settings, locale);
        return text(language, "server.rule.createState")
                .replace("{initial}", option(concept, statusField, initial, language))
                .replace("{state}", option(concept, statusField, asked, language));
    }

    /** The change of status is not this person's to make. */
    public static String notAllowed(CompiledSettings settings, CompiledConcept concept, String statusField,
                                    String from, String to, String locale) {
        String language = language(settings, locale);
        return text(language, "server.rule.notAllowed")
                .replace("{from}", option(concept, statusField, from, language))
                .replace("{to}", option(concept, statusField, to, language));
    }

    /** The change of status needs values that are still empty. */
    public static String needs(CompiledSettings settings, CompiledConcept concept, String statusField,
                               String to, Collection<String> fields, String locale) {
        String language = language(settings, locale);
        return text(language, "server.rule.needs")
                .replace("{to}", option(concept, statusField, to, language))
                .replace("{fields}", labels(concept, fields, language));
    }

    /** A change or delete of a record whose lifecycle state is terminal. */
    public static String recordClosed(CompiledSettings settings, CompiledConcept concept, String statusField,
                                      String state, String locale) {
        String language = language(settings, locale);
        return textOr(language, "server.rule.closed",
                "This record is {state}, a final state: only an administrator can change or delete it.",
                "Este registro est\u00e1 como {state}, um estado final: s\u00f3 um administrador pode "
                        + "alter\u00e1-lo ou exclu\u00ed-lo.")
                .replace("{state}", option(concept, statusField, state, language));
    }

    /** A file field was given something that is not a file of the caller's to attach. */
    public static String fileRefused(CompiledSettings settings, CompiledConcept concept, String field, String locale) {
        String language = language(settings, locale);
        return textOr(language, "server.rule.file",
                "{field} does not take this file. Upload the file again.",
                "{field} n\u00e3o aceita este arquivo. Envie o arquivo novamente.")
                .replace("{field}", labels(concept, List.of(field), language));
    }

    /** A total or group asked about a value this person is not shown on every record. */
    public static String fieldNotShown(CompiledSettings settings, CompiledConcept concept, String field, String locale) {
        String language = language(settings, locale);
        return textOr(language, "server.rule.hiddenField",
                "{field} is not shown to you on every record, so it cannot be used to total or group records.",
                "{field} n\u00e3o aparece para voc\u00ea em todos os registros, ent\u00e3o n\u00e3o pode ser usado "
                        + "para totalizar ou agrupar registros.")
                .replace("{field}", labels(concept, List.of(field), language));
    }

    /** The asked-for locale, else the app's own, else English. */
    private static String language(CompiledSettings settings, String locale) {
        if (locale != null && !locale.isBlank()) {
            return locale.trim();
        }
        String declared = settings == null ? null : settings.getLocale();
        return declared == null || declared.isBlank() ? "en" : declared.trim();
    }

    /** {@link #text}, with the two supported languages for an id the platform catalogue does not carry. */
    private static String textOr(String language, String id, String english, String portuguese) {
        String declared = text(language, id);
        if (declared != null) {
            return declared;
        }
        return language.toLowerCase(Locale.ROOT).startsWith("pt") ? portuguese : english;
    }

    private static String text(String language, String id) {
        return PlatformStrings.localeDefaults(language).getOrDefault(id, PlatformStrings.DEFAULTS.get(id));
    }

    private static String labels(CompiledConcept concept, Collection<String> fields, String language) {
        List<String> labels = new ArrayList<>();
        for (String name : fields) {
            CompiledField field = concept == null ? null : field(concept, name);
            String label = null;
            if (field != null && field.getUi() != null) {
                String declared = field.getUi().getLabel();
                label = LabelResolver.resolve(declared == null || declared.isBlank() ? null : declared,
                        field.getUi().getLabelLocales(), language);
            }
            labels.add(label == null || label.isBlank() ? DisplayLabels.humanize(name) : label);
        }
        return String.join(", ", labels);
    }

    private static String option(CompiledConcept concept, String statusField, String value, String language) {
        CompiledField field = concept == null || statusField == null ? null : field(concept, statusField);
        if (field != null && value != null) {
            for (CompiledEnumOption option : field.getEnumOptions()) {
                if (option != null && value.equalsIgnoreCase(option.getValue())) {
                    String declared = option.getLabel() == null || option.getLabel().isBlank() ? value : option.getLabel();
                    return LabelResolver.resolve(declared, option.getLabelLocales(), language);
                }
            }
        }
        return value == null ? "" : value;
    }

    private static CompiledField field(CompiledConcept concept, String name) {
        String wanted = name.toLowerCase(Locale.ROOT);
        for (CompiledField field : concept.getFields()) {
            if (field != null && field.getName() != null && field.getName().toLowerCase(Locale.ROOT).equals(wanted)) {
                return field;
            }
        }
        return null;
    }
}
