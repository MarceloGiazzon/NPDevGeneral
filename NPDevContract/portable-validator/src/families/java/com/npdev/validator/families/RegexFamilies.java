package com.npdev.validator.families;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Writes the character family names Java accepts in a regular expression, asking Java itself. Argument: the file to write. */
public final class RegexFamilies {
    private static final String[] FAMILIES = ("Cn Lu Ll Lt Lm Lo Mn Me Mc Nd Nl No Zs Zl Zp Cc Cf Co Cs Pd Ps Pe Pc Po Sm Sc Sk So Pi Pf "
            + "L M N Z C P S LC LD L1 all ASCII Alnum Alpha Blank Cntrl Digit Graph Lower Print Punct Space Upper XDigit javaLowerCase "
            + "javaUpperCase javaAlphabetic javaIdeographic javaTitleCase javaDigit javaDefined javaLetter javaLetterOrDigit "
            + "javaJavaIdentifierStart javaJavaIdentifierPart javaUnicodeIdentifierStart javaUnicodeIdentifierPart "
            + "javaIdentifierIgnorable javaSpaceChar javaWhitespace javaISOControl javaMirrored").split(" ");
    private static final String[] PROPERTIES = ("ALPHABETIC ASSIGNED CONTROL HEXDIGIT HEX_DIGIT IDEOGRAPHIC JOINCONTROL JOIN_CONTROL "
            + "LETTER LOWERCASE NONCHARACTERCODEPOINT NONCHARACTER_CODE_POINT TITLECASE PUNCTUATION UPPERCASE WHITESPACE WHITE_SPACE "
            + "WORD EMOJI EMOJI_PRESENTATION EMOJI_MODIFIER EMOJI_MODIFIER_BASE EMOJI_COMPONENT EXTENDED_PICTOGRAPHIC").split(" ");

    private RegexFamilies() {
    }

    public static void main(String[] args) throws IOException {
        Set<String> out = new TreeSet<>();
        for (String name : FAMILIES) {
            keep(out, "family " + name, name);
        }
        for (String name : PROPERTIES) {
            keep(out, "property " + name, "Is" + name);
        }
        for (Character.UnicodeScript script : Character.UnicodeScript.values()) {
            keep(out, "script " + script.name(), "script=" + script.name());
        }
        char[] code = new char[4];
        for (int i = 0; i < 26 * 26 * 26 * 26; i++) {
            for (int k = 3, rest = i; k >= 0; k--, rest /= 26) {
                code[k] = (char) ('A' + rest % 26);
            }
            String name = new String(code);
            try {
                Character.UnicodeScript.forName(name);
                out.add("script " + name);
            } catch (IllegalArgumentException unknown) {
                // not a script
            }
        }
        Set<String> blocks = new TreeSet<>();
        for (int c = 0; c <= Character.MAX_CODE_POINT; c += 16) {
            Character.UnicodeBlock block = Character.UnicodeBlock.of(c);
            if (block != null) {
                blocks.add(block.toString());
            }
        }
        // A block answers to its own name, with spaces and hyphens, and to the name without the spaces.
        for (String block : blocks) {
            String[] words = block.toUpperCase(Locale.ROOT).split("_");
            int ways = (int) Math.pow(4, words.length - 1);
            for (int way = 0; way < ways; way++) {
                StringBuilder name = new StringBuilder(words[0]);
                for (int k = 1, rest = way; k < words.length; k++, rest /= 4) {
                    name.append(new String[] {"_", " ", "-", ""}[rest % 4]).append(words[k]);
                }
                try {
                    Character.UnicodeBlock.forName(name.toString());
                    out.add("block " + name);
                } catch (IllegalArgumentException unknown) {
                    // not a spelling of it
                }
            }
        }
        Path file = Path.of(args[0]);
        Files.createDirectories(file.getParent());
        Files.writeString(file, String.join("\n", out));
    }

    private static void keep(Set<String> out, String entry, String name) {
        try {
            Pattern.compile("\\p{" + name + "}");
            out.add(entry);
        } catch (PatternSyntaxException unknown) {
            // this Java does not have it
        }
    }
}
