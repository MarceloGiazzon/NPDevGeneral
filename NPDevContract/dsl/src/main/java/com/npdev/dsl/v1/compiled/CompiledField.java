package com.npdev.dsl.v1.compiled;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class CompiledField {
    private final String name;
    private final String dslType;
    private final String javaType;
    private final boolean id;
    private final boolean required;
    private final boolean unique;
    private final List<String> enumValues;
    private final List<CompiledEnumOption> enumOptions;
    private final String referenceTarget;
    private final CompiledReferenceSemantics referenceSemantics;
    private final String domainType;
    private final CompiledSchema schema;
    private final CompiledPresentationMetadata ui;
    private final String connectable;
    private final String renamedFrom;
    private final CompiledFileMetadata file;
    private final boolean sensitive;
    private final boolean personal;
    private final CompiledFieldPicker picker;
    private final CompiledFieldAccess access;
    private final String uid;

    public CompiledField(String name, String dslType, String javaType, boolean id, boolean required, boolean unique) {
        this(name, dslType, javaType, id, required, unique, List.of(), null, null, null, null, List.of(), null);
    }

    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget, null, null, null, List.of(), null);
    }

    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledSchema schema
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget, null, null, schema, List.of(), null);
    }

    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            String domainType,
            CompiledSchema schema
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget, null, domainType, schema, List.of(), null);
    }

    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions,
            CompiledPresentationMetadata ui
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget,
                referenceSemantics, domainType, schema, enumOptions, ui, null);
    }

    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions,
            CompiledPresentationMetadata ui,
            String connectable
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget,
                referenceSemantics, domainType, schema, enumOptions, ui, connectable, null);
    }

    /** Declares this field is a rename of a previously-existing column, not a brand-new one (see getRenamedFrom). */
    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions,
            CompiledPresentationMetadata ui,
            String connectable,
            String renamedFrom
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget, referenceSemantics,
                domainType, schema, enumOptions, ui, connectable, renamedFrom, null);
    }

    /** LIFT-UPLOAD-P2: {@code file} carries a `file`-typed field's contentTypes/maxSizeBytes/multiple. */
    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions,
            CompiledPresentationMetadata ui,
            String connectable,
            String renamedFrom,
            CompiledFileMetadata file
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget, referenceSemantics,
                domainType, schema, enumOptions, ui, connectable, renamedFrom, file, false);
    }

    /** ADR-0009: {@code sensitive} marks this field for external-AI pack redaction (model.schema.json's field.sensitive). */
    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions,
            CompiledPresentationMetadata ui,
            String connectable,
            String renamedFrom,
            CompiledFileMetadata file,
            boolean sensitive
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget, referenceSemantics,
                domainType, schema, enumOptions, ui, connectable, renamedFrom, file, sensitive, null);
    }

    /** B16/B19 (Move 9 A3): {@code picker} carries this field's declared picker filter/multiSelect. */
    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions,
            CompiledPresentationMetadata ui,
            String connectable,
            String renamedFrom,
            CompiledFileMetadata file,
            boolean sensitive,
            CompiledFieldPicker picker
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget, referenceSemantics,
                domainType, schema, enumOptions, ui, connectable, renamedFrom, file, sensitive, picker, null);
    }

    /** R5.5: {@code access} carries this field's declared {read, write} authorization rule --
     *  compiled form of {@link com.npdev.dsl.v1.ast.FieldAst#getAccess()}. */
    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions,
            CompiledPresentationMetadata ui,
            String connectable,
            String renamedFrom,
            CompiledFileMetadata file,
            boolean sensitive,
            CompiledFieldPicker picker,
            CompiledFieldAccess access
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget, referenceSemantics,
                domainType, schema, enumOptions, ui, connectable, renamedFrom, file, sensitive, picker, access, null);
    }

    /** REG-209 (B1 lift): a stable identity for this field, generated once and never reused -- see getUid. */
    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions,
            CompiledPresentationMetadata ui,
            String connectable,
            String renamedFrom,
            CompiledFileMetadata file,
            boolean sensitive,
            CompiledFieldPicker picker,
            CompiledFieldAccess access,
            String uid
    ) {
        this(name, dslType, javaType, id, required, unique, enumValues, referenceTarget, referenceSemantics,
                domainType, schema, enumOptions, ui, connectable, renamedFrom, file, sensitive, picker, access, uid,
                false);
    }

    /** {@code personal}: the value is about a person; on a reference, the record is about the person it points to. */
    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions,
            CompiledPresentationMetadata ui,
            String connectable,
            String renamedFrom,
            CompiledFileMetadata file,
            boolean sensitive,
            CompiledFieldPicker picker,
            CompiledFieldAccess access,
            String uid,
            boolean personal
    ) {
        this.personal = personal;
        this.name = name;
        this.dslType = dslType;
        this.javaType = javaType;
        this.id = id;
        this.required = required;
        this.unique = unique;
        this.enumValues = enumValues == null ? List.of() : new ArrayList<>(enumValues);
        this.enumOptions = enumOptions == null ? List.of() : new ArrayList<>(enumOptions);
        this.referenceTarget = referenceTarget;
        this.referenceSemantics = referenceSemantics;
        this.domainType = domainType;
        this.schema = schema;
        this.ui = ui;
        this.connectable = connectable;
        this.renamedFrom = renamedFrom;
        this.file = file;
        this.sensitive = sensitive;
        this.picker = picker;
        this.access = access;
        this.uid = uid;
    }

    public CompiledField(
            String name,
            String dslType,
            String javaType,
            boolean id,
            boolean required,
            boolean unique,
            List<String> enumValues,
            String referenceTarget,
            CompiledReferenceSemantics referenceSemantics,
            String domainType,
            CompiledSchema schema,
            List<CompiledEnumOption> enumOptions
    ) {
        this(
                name,
                dslType,
                javaType,
                id,
                required,
                unique,
                enumValues,
                referenceTarget,
                referenceSemantics,
                domainType,
                schema,
                enumOptions,
                null
        );
    }

    public String getName() { return name; }
    public String getDslType() { return dslType; }
    public String getJavaType() { return javaType; }
    public boolean isId() { return id; }
    public boolean isRequired() { return required; }
    public boolean isUnique() { return unique; }
    public List<String> getEnumValues() { return Collections.unmodifiableList(enumValues); }
    public List<CompiledEnumOption> getEnumOptions() { return Collections.unmodifiableList(enumOptions); }
    public String getReferenceTarget() { return referenceTarget; }
    public CompiledReferenceSemantics getReferenceSemantics() { return referenceSemantics; }
    public String getDomainType() { return domainType; }
    public CompiledSchema getSchema() { return schema; }
    public CompiledPresentationMetadata getUi() { return ui; }
    public String getConnectable() { return connectable; }
    /** The previous field name this field was renamed from, or null if this is not a declared rename. */
    public String getRenamedFrom() { return renamedFrom; }
    /** LIFT-UPLOAD-P2: contentTypes/maxSizeBytes/multiple for a `file`-typed field; null otherwise. */
    public CompiledFileMetadata getFile() { return file; }
    /** ADR-0009: true when this field is marked sensitive for external-AI pack redaction. */
    public boolean isSensitive() { return sensitive; }
    /** True when this field is marked {@code personal} (the anonymise-a-person request). */
    public boolean isPersonal() { return personal; }
    /** B16/B19 (Move 9 A3): this field's declared picker filter/multiSelect, or null if undeclared. */
    public CompiledFieldPicker getPicker() { return picker; }
    /** R5.5: this field's declared {read, write} authorization rule, or null if undeclared. */
    public CompiledFieldAccess getAccess() { return access; }
    /** REG-209 (B1 lift): a stable identity for this field, generated once and never reused
     *  (npdev migrate assign-uids stamps one); null if the field declares none. */
    public String getUid() { return uid; }
}
