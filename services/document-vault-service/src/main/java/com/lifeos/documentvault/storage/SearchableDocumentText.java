package com.lifeos.documentvault.storage;

/** A verified text projection and whether its final boundary was imposed by extraction. */
public record SearchableDocumentText(String text, boolean truncated) {

    @Override
    public String toString() {
        return "SearchableDocumentText[redacted]";
    }
}
