package llc.feelingfroggy.finances.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * What a symbol is called, for a person who does not know the ticker. The only place a name is made fit to
 * show, and the only place one is put into a sentence.
 *
 * <p>A name is the price source's own, or else the positions file's. A symbol with neither is the ticker
 * alone: nothing is guessed, and nothing is asked for here ({@link SymbolProfileService#fillNames} does
 * that). A name is text from outside, and is only ever shown as text.
 */
@Service
public class SymbolNames {

    /** What kind of share it is, at the end of a name. "Common Stock Index Fund" is not that. */
    private static final Pattern KIND_OF_SHARE = Pattern.compile("""
        (?ix) [\\s,-]+ (?:class\\s+[a-z]\\d?\\s+)?
        (?: common\\s+(?:stock|shares?|units?) | ordinary\\s+shares? | capital\\s+stock
          | (?:subordinate|limited)\\s+voting\\s+shares?
          | (?:(?:un)?sponsored\\s+)?(?:adrs?|american\\s+depositary\\s+(?:shares?|receipts?)) )
        (?: \\s*,?\\s* (?: \\(.*\\) | (?:\\$?[\\d.]+|no|without)\\s+par\\s+value.* | par\\s+value.* | each\\s+represent.* ) )?
        $""");
    /** Not "Company", "Trust" or "Holdings": those are words of the name. */
    private static final Pattern INCORPORATED = Pattern.compile(
        "(?i),?\\s+(?:inc|incorporated|corp|corporation|ltd|plc)\\.?$");
    private static final Pattern CUT_SHORT = Pattern.compile("(?i)(?:^|.*\\s)(?:the|and|of|for|&)$");

    /** @param name as it is shown */
    public record Name(String symbol, String name) {
    }

    private final JdbcTemplate jdbc;

    public SymbolNames(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A source's name as it is shown, or null when it says no more than the ticker does. */
    static String shown(String symbol, String raw) {
        if (raw == null) {
            return null;
        }
        String name = raw.replaceAll("[\\p{C}\\s]+", " ").strip();
        name = without(KIND_OF_SHARE, name);
        name = without(INCORPORATED, name);
        return name.isEmpty() || name.equalsIgnoreCase(symbol) ? null : name;
    }

    private static String without(Pattern end, String name) {
        String rest = end.matcher(name).replaceFirst("").strip();
        return rest.length() < 2 || CUT_SHORT.matcher(rest).matches() ? name : rest;
    }

    /** The names of everything that is or was held, watched, alerted on or ordered. Cash has none. */
    public Known known(Long userId) {
        var names = new HashMap<String, String>();
        jdbc.query("""
            SELECT s.symbol, COALESCE(k.source_name, s.name) AS name
            FROM security s JOIN v_security_kind k ON k.security_id = s.id
            WHERE s.user_id = ? AND NOT s.is_cash AND COALESCE(k.source_name, s.name) IS NOT NULL
              AND (EXISTS (SELECT 1 FROM holding h WHERE h.security_id = s.id)
                   OR EXISTS (SELECT 1 FROM watchlist w WHERE w.security_id = s.id)
                   OR EXISTS (SELECT 1 FROM price_alert a WHERE a.security_id = s.id)
                   OR EXISTS (SELECT 1 FROM trade_order o WHERE o.security_id = s.id))
            """, rs -> {
                String name = shown(rs.getString("symbol"), rs.getString("name"));
                if (name != null) {
                    names.put(rs.getString("symbol"), name);
                }
            }, userId);
        return new Known(names);
    }

    /** The names at one moment, and how they are put into text. */
    public static final class Known {

        private final Map<String, String> names;
        /** A known symbol as a word of its own: not the K of 8-K, the B of BRK.B, or the PM of 4:30 PM. */
        private final Pattern mention;

        Known(Map<String, String> names) {
            this.names = Map.copyOf(names);
            this.mention = names.isEmpty() ? null : Pattern.compile(
                "(?<![A-Za-z0-9&])(?<![A-Za-z0-9][./-])(?<!:\\d\\d )(?:" + names.keySet().stream()
                    .sorted(Comparator.comparingInt(String::length).reversed()).map(Pattern::quote)
                    .collect(Collectors.joining("|")) + ")(?![A-Za-z0-9&])(?![./-][A-Za-z0-9])");
        }

        /** Or null when there is none on record. */
        public String of(String symbol) {
            return names.get(symbol);
        }

        /** "XYZ (Example Bond ETF)", or the ticker alone. */
        public String inFull(String symbol) {
            String name = names.get(symbol);
            return name == null ? symbol : symbol + " (" + name + ")";
        }

        /**
         * A line of a longer message with each share in full where the message first names it, and by its
         * ticker after that.
         *
         * @param said the symbols the message has named so far. What this line names is added
         */
        String firstInFull(String line, Set<String> said) {
            if (mention == null) {
                return line;
            }
            String plain = withoutNames(line);
            return mention.matcher(plain).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(
                said.add(m.group()) && !plain.startsWith(" (", m.end()) ? inFull(m.group()) : m.group()));
        }

        /** The shares a text goes by ticker only, in the order it has them. For what was written before names were. */
        List<Name> leftOut(String text) {
            if (mention == null || text == null) {
                return List.of();
            }
            var written = names.keySet().stream().filter(s -> text.contains(inFull(s))).collect(Collectors.toSet());
            String plain = withoutNames(text);
            var found = new LinkedHashSet<String>();
            mention.matcher(plain).results().forEach(m -> {
                if (plain.startsWith(" (", m.end())) {
                    // Under the name it had then.
                    written.add(m.group());
                }
                found.add(m.group());
            });
            found.removeAll(written);
            var left = new ArrayList<Name>();
            found.forEach(s -> left.add(new Name(s, names.get(s))));
            return left;
        }

        /** A name can have another share's ticker in it, which is no mention of that share. */
        private String withoutNames(String text) {
            String plain = text;
            for (String symbol : names.keySet()) {
                plain = plain.replace(inFull(symbol), symbol);
            }
            return plain;
        }
    }
}
