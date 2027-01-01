package com.oilij.lantvremote.session;

import java.util.Objects;

/**
 * Immutable snapshot of the Android TV IME text field state synchronized over Protocol v2.
 */
public final class ImeStateSnapshot {

    public static final ImeStateSnapshot EMPTY = new ImeStateSnapshot(
            false,
            0,
            0,
            "",
            0,
            0,
            "",
            "",
            false
    );

    public final boolean hasLiveField;
    public final int imeCounter;
    public final int fieldCounter;
    public final String text;
    public final int selectionStart;
    public final int selectionEnd;
    public final String fieldLabel;
    public final String appPackage;
    public final boolean editInFlight;

    public ImeStateSnapshot(
            boolean hasLiveField,
            int imeCounter,
            int fieldCounter,
            String text,
            int selectionStart,
            int selectionEnd,
            String fieldLabel,
            String appPackage,
            boolean editInFlight
    ) {
        this.hasLiveField = hasLiveField;
        this.imeCounter = imeCounter;
        this.fieldCounter = fieldCounter;
        this.text = text != null ? text : "";
        this.selectionStart = selectionStart;
        this.selectionEnd = selectionEnd;
        this.fieldLabel = fieldLabel != null ? fieldLabel : "";
        this.appPackage = appPackage != null ? appPackage : "";
        this.editInFlight = editInFlight;
    }

    public boolean hasLiveField() {
        return hasLiveField;
    }

    public int getImeCounter() {
        return imeCounter;
    }

    public int getFieldCounter() {
        return fieldCounter;
    }

    public String getText() {
        return text;
    }

    public int getSelectionStart() {
        return selectionStart;
    }

    public int getSelectionEnd() {
        return selectionEnd;
    }

    public String getFieldLabel() {
        return fieldLabel;
    }

    public String getAppPackage() {
        return appPackage;
    }

    public boolean isEditInFlight() {
        return editInFlight;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ImeStateSnapshot)) {
            return false;
        }
        ImeStateSnapshot that = (ImeStateSnapshot) o;
        return hasLiveField == that.hasLiveField
                && imeCounter == that.imeCounter
                && fieldCounter == that.fieldCounter
                && selectionStart == that.selectionStart
                && selectionEnd == that.selectionEnd
                && editInFlight == that.editInFlight
                && text.equals(that.text)
                && fieldLabel.equals(that.fieldLabel)
                && appPackage.equals(that.appPackage);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                hasLiveField,
                imeCounter,
                fieldCounter,
                text,
                selectionStart,
                selectionEnd,
                fieldLabel,
                appPackage,
                editInFlight
        );
    }

    @Override
    public String toString() {
        return "ImeStateSnapshot{"
                + "hasLiveField=" + hasLiveField
                + ", imeCounter=" + imeCounter
                + ", fieldCounter=" + fieldCounter
                + ", textLength=" + text.length()
                + ", selectionStart=" + selectionStart
                + ", selectionEnd=" + selectionEnd
                + ", fieldLabel='" + fieldLabel + '\''
                + ", appPackage='" + appPackage + '\''
                + ", editInFlight=" + editInFlight
                + '}';
    }
}
