package org.example.updater.ui;

import java.util.Locale;

/**
 * The window's few strings: English, or Czech when the system locale's language is Czech. Kept in
 * code rather than a resource bundle — five strings do not justify the lookup machinery, and a
 * missing bundle could not then break the window.
 */
record Messages(
        String preparing,
        String downloadingFormat,
        String downloadingGeneric,
        String verifying,
        String installing) {

    static final Messages ENGLISH = new Messages(
            "Preparing the update…",
            "Downloading update %s…",
            "Downloading the update…",
            "Verifying the update…",
            "Installing the update…");

    static final Messages CZECH = new Messages(
            "Připravuje se aktualizace…",
            "Stahuje se aktualizace %s…",
            "Stahuje se aktualizace…",
            "Ověřuje se aktualizace…",
            "Instaluje se aktualizace…");

    /** For the system's display locale ({@link Locale.Category#DISPLAY}: the UI language, which on
     * macOS and Windows can differ from the formatting locale). */
    static Messages forSystem() {
        return forLocale(Locale.getDefault(Locale.Category.DISPLAY));
    }

    /** Czech for any {@code cs} locale ({@code cs}, {@code cs_CZ}, ...), English otherwise. */
    static Messages forLocale(Locale locale) {
        return locale != null && "cs".equals(locale.getLanguage()) ? CZECH : ENGLISH;
    }

    /** The downloading label for {@code release}, or the generic one while it is still unknown. */
    String downloading(String release) {
        return release == null || release.isEmpty() ? downloadingGeneric : String.format(downloadingFormat, release);
    }
}
