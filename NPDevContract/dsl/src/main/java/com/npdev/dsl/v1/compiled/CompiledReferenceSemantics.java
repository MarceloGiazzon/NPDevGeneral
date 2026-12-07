package com.npdev.dsl.v1.compiled;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class CompiledReferenceSemantics {
    private final String target;
    private final boolean multiple;
    private final String displayField;
    private final List<String> searchFields;
    private final List<String> previewFields;
    private final String inlineCreatePolicy;
    private final String displayTemplate;
    private final List<String> pickerColumns;
    private final String previewCardTemplate;
    private final String defaultFilter;
    private final String via;
    private final String onDelete;
    private final boolean linkWithoutRead;

    public CompiledReferenceSemantics(
            String target,
            boolean multiple,
            String displayField,
            List<String> searchFields,
            List<String> previewFields,
            String inlineCreatePolicy,
            String displayTemplate,
            List<String> pickerColumns,
            String previewCardTemplate,
            String defaultFilter
    ) {
        this(target, multiple, displayField, searchFields, previewFields, inlineCreatePolicy,
                displayTemplate, pickerColumns, previewCardTemplate, defaultFilter, null, null);
    }

    public CompiledReferenceSemantics(
            String target,
            boolean multiple,
            String displayField,
            List<String> searchFields,
            List<String> previewFields,
            String inlineCreatePolicy,
            String displayTemplate,
            List<String> pickerColumns,
            String previewCardTemplate,
            String defaultFilter,
            String via,
            String onDelete
    ) {
        this(target, multiple, displayField, searchFields, previewFields, inlineCreatePolicy,
                displayTemplate, pickerColumns, previewCardTemplate, defaultFilter, via, onDelete, false);
    }

    public CompiledReferenceSemantics(
            String target,
            boolean multiple,
            String displayField,
            List<String> searchFields,
            List<String> previewFields,
            String inlineCreatePolicy,
            String displayTemplate,
            List<String> pickerColumns,
            String previewCardTemplate,
            String defaultFilter,
            String via,
            String onDelete,
            boolean linkWithoutRead
    ) {
        this.target = target;
        this.multiple = multiple;
        this.displayField = displayField;
        this.searchFields = searchFields == null ? List.of() : new ArrayList<>(searchFields);
        this.previewFields = previewFields == null ? List.of() : new ArrayList<>(previewFields);
        this.inlineCreatePolicy = inlineCreatePolicy;
        this.displayTemplate = displayTemplate;
        this.pickerColumns = pickerColumns == null ? List.of() : new ArrayList<>(pickerColumns);
        this.previewCardTemplate = previewCardTemplate;
        this.defaultFilter = defaultFilter;
        this.via = via;
        this.onDelete = onDelete;
        this.linkWithoutRead = linkWithoutRead;
    }

    public String getTarget() {
        return target;
    }

    public boolean isMultiple() {
        return multiple;
    }

    public String getDisplayField() {
        return displayField;
    }

    public List<String> getSearchFields() {
        return Collections.unmodifiableList(searchFields);
    }

    public List<String> getPreviewFields() {
        return Collections.unmodifiableList(previewFields);
    }

    public String getInlineCreatePolicy() {
        return inlineCreatePolicy;
    }

    public String getDisplayTemplate() {
        return displayTemplate;
    }

    public List<String> getPickerColumns() {
        return Collections.unmodifiableList(pickerColumns);
    }

    public String getPreviewCardTemplate() {
        return previewCardTemplate;
    }

    public String getDefaultFilter() {
        return defaultFilter;
    }

    /** Anchor field on the target this port binds to ({@code via}); null/blank means the target's id. */
    public String getVia() {
        return via;
    }

    /** Referential integrity on target delete: restrict|cascade|nullify; null/blank means restrict. */
    public String getOnDelete() {
        return onDelete;
    }

    /**
     * REG-372: the writer of this field may point it at a row of the target it cannot READ (the target's
     * {@code access.read} is not required for the write); tenant and existence are still checked. Default false.
     */
    public boolean isLinkWithoutRead() {
        return linkWithoutRead;
    }
}
