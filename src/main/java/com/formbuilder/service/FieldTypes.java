package com.formbuilder.service;

import java.util.List;

/**
 * Canonical set of field types supported by the form renderer. Single source of truth,
 * referenced by the prompt builder so the allowed-type list is never duplicated.
 */
public final class FieldTypes {

    private FieldTypes() {
    }

    public static final List<String> ALL = List.of(
            "text", "textarea", "whole_number", "decimal_number", "currency", "percentage",
            "email", "email_confirm", "password", "password_confirm", "phone", "url",
            "radio_yes_no", "radio_group", "checkbox_single", "checkbox_group", "toggle_switch",
            "dropdown", "multiselect", "date", "date_range", "time", "datetime", "month", "year",
            "file_upload", "multiple_file_upload", "image_upload", "drag_drop_upload", "doc_preview",
            "address", "rich_text", "comments", "signature", "slider", "color_picker");

    public static final List<String> VALID_INTENTS = List.of("chat", "build_form", "edit_form");

    public static boolean isValid(String type) {
        return type != null && ALL.contains(type);
    }
}
