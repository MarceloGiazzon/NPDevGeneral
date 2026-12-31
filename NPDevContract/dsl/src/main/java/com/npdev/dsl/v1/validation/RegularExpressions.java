package com.npdev.dsl.v1.validation;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Whether a regular expression the author wrote is one the generated app can run. The portable validator
 * ({@code NPDevContract/portable-validator}) has its own class of this name, because its engine is not Java's.
 */
public final class RegularExpressions {
    private RegularExpressions() {
    }

    public static boolean isValid(String regex) {
        try {
            Pattern.compile(regex);
            return true;
        } catch (PatternSyntaxException invalid) {
            return false;
        }
    }
}
