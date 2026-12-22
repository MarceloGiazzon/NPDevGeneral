package com.npdev.dsl.v1.validation;

import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.ast.SettingsAst;
import com.npdev.dsl.v1.expr.DateFunctions;

import java.util.List;

/**
 * S-3: the app-level settings the admin experience carries ({@code experiences[].admin}: {@code locale},
 * {@code strings}, and now {@code timeZone}). Only {@code timeZone} needs a semantic check -- the schema cannot know
 * which ids Java's time-zone database has.
 *
 * <p>The accepted spelling is an IANA <b>region</b> id ({@code America/Sao_Paulo}, {@code Europe/Lisbon}) or
 * {@code UTC}. A bare offset ({@code -03:00}, {@code UTC+3}, {@code GMT-3}) is refused on purpose: it names today's
 * offset, not a place, so it silently loses the daylight-saving rules of that place the day they change. Case matters
 * (Java and the browser's {@code Intl} both refuse {@code america/sao_paulo}).</p>
 */
final class SettingsValidation {

    private SettingsValidation() {
    }

    static void validateTimeZone(ModelAst modelAst, List<String> errors) {
        SettingsAst settings = modelAst.getSettings();
        if (settings == null || settings.getTimeZone() == null) {
            return;
        }
        String declared = settings.getTimeZone();
        if (DateFunctions.regionZone(declared) == null) {
            errors.add("Settings: timeZone '" + declared + "' is not an IANA time-zone region id -- suggestedFix: write a "
                    + "region id such as \"America/Sao_Paulo\", \"Europe/Lisbon\" or \"UTC\" (exact case; a fixed offset "
                    + "such as \"-03:00\" is not accepted because it would lose the daylight-saving rules), or remove "
                    + "'timeZone' to stay in UTC");
        }
    }
}
