package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import llc.feelingfroggy.finances.ai.ParsedMovement;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Keeps what a brokerage history says moved ({@code security_movement}, V26). It writes that table
 * and the securities it names, and nothing else: no row here is money and none reaches the ledger.
 */
@Service
public class MovementService {

    private static final int LONGEST_SYMBOL = 32;

    private final JdbcTemplate jdbc;

    public MovementService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** One file's movements. Rows alike in every way are counted within it, as transactions are. */
    public Keeper keeper(Long userId, Long batchId) {
        return new Keeper(userId, batchId);
    }

    public final class Keeper {
        private final Long userId;
        private final Long batchId;
        private final Map<String, Integer> seen = new HashMap<>();
        /** Every key this file has, so a hole can be told from one that was only read better now. */
        private final Set<String> keys = new HashSet<>();
        private final List<Object[]> readNow = new ArrayList<>();
        private final List<Rounded> rounded = new ArrayList<>();
        private int added;
        private int valued;
        private int healed;
        private int replaced;
        /** Every account, day and wording this file has a row for, kept or left out. */
        private final Set<List<Object>> rows = new HashSet<>();

        private Keeper(Long userId, Long batchId) {
            this.userId = userId;
            this.batchId = batchId;
        }

        public void keep(Long accountId, ParsedMovement row) {
            // The one identity there is (TransactionService), with the shares told to it as well.
            String told = told(row);
            rows.add(List.of(accountId, row.tradeDate(), row.description()));
            String key = TransactionService.dedupeKey(accountId, row.tradeDate(), row.cash(), told);
            int occurrence = seen.merge(key, 1, Integer::sum);
            if (occurrence > 1) {
                key = TransactionService.dedupeKey(accountId, row.tradeDate(), row.cash(), told, null, occurrence);
            }
            keys.add(key);
            int inserted = jdbc.update("""
                INSERT INTO security_movement (user_id, account_id, security_id, security_name, trade_date, kind,
                                               quantity, cash, readable, description, import_batch_id, dedupe_key,
                                               stated_value, price)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (account_id, dedupe_key) DO NOTHING
                """, userId, accountId, security(row), cut(row.securityName()), row.tradeDate(), row.kind(),
                row.quantity(), row.cash(), row.readable(), row.description(), batchId, key, row.statedValue(),
                row.price());
            added += inserted;
            if (inserted == 0 && (row.statedValue() != null || row.price() != null)) {
                // Kept before these figures were. They are no part of the identity, so the row is the same row.
                valued += jdbc.update("""
                    UPDATE security_movement SET stated_value = COALESCE(stated_value, ?), price = COALESCE(price, ?)
                    WHERE account_id = ? AND dedupe_key = ?
                      AND (stated_value IS NULL AND ?::numeric IS NOT NULL OR price IS NULL AND ?::numeric IS NOT NULL)
                    """, row.statedValue(), row.price(), accountId, key, row.statedValue(), row.price());
            }
            if (inserted > 0 && row.readable()) {
                readNow.add(new Object[] {accountId, row.tradeDate(), row.description()});
            }
        }

        /**
         * A row that moved fewer shares than its file can show. Nothing is kept for it. An import from
         * before that was understood kept it as one nobody could read, and {@link #finish} drops that.
         */
        public void leaveOut(Long accountId, ParsedMovement row) {
            rounded.add(new Rounded(accountId, row));
            rows.add(List.of(accountId, row.tradeDate(), row.description()));
        }

        /**
         * Call once, after the last row. A row an earlier import could not read and this one can has
         * two lines by now; the unreadable one goes, unless this file still has it.
         *
         * @return how many movements were added
         */
        public int finish() {
            for (Object[] row : readNow) {
                var holes = jdbc.query("""
                    SELECT id, dedupe_key FROM security_movement
                    WHERE account_id = ? AND trade_date = ? AND description = ? AND NOT readable
                    """, (rs, i) -> Map.entry(rs.getLong("id"), rs.getString("dedupe_key")), row);
                holes.stream().filter(hole -> !keys.contains(hole.getValue()))
                    .forEach(hole -> jdbc.update("DELETE FROM security_movement WHERE id = ?", hole.getKey()));
            }
            // Rows alike in every way were told apart by counting. The ones this file still cannot read
            // have the first of those counts, so the ones after them are the rounded ones.
            for (Rounded r : rounded) {
                String told = told(r.row());
                int occurrence = seen.merge(TransactionService.dedupeKey(r.accountId(), r.row().tradeDate(),
                    r.row().cash(), told), 1, Integer::sum);
                healed += jdbc.update("""
                    DELETE FROM security_movement WHERE account_id = ? AND dedupe_key = ? AND NOT readable
                    """, r.accountId(), TransactionService.dedupeKey(r.accountId(), r.row().tradeDate(),
                    r.row().cash(), told, null, occurrence));
            }
            // The same row of the same file, read another way before: a fee once taken for a sale, say.
            // Its shares and cash are part of its identity, so the old reading is still here beside the
            // new one and both would be counted. This file has the row and no longer reads it that way.
            for (List<Object> row : rows) {
                var here = jdbc.query("""
                    SELECT id, dedupe_key FROM security_movement
                    WHERE account_id = ? AND trade_date = ? AND description = ?
                    """, (rs, i) -> Map.entry(rs.getLong("id"), rs.getString("dedupe_key")), row.toArray());
                for (var old : here) {
                    if (!keys.contains(old.getValue())) {
                        replaced += jdbc.update("DELETE FROM security_movement WHERE id = ?", old.getKey());
                    }
                }
            }
            return added;
        }

        /** How many rows an earlier import had read another way, and this one replaced or left out. */
        public int replaced() {
            return replaced;
        }

        /** How many rows an earlier import could not read turned out to be rounded to nothing. */
        public int healed() {
            return healed;
        }

        /** How many rows already here were given the dollar figure beside their shares. */
        public int valued() {
            return valued;
        }

        private Long security(ParsedMovement row) {
            String symbol = row.symbol();
            if (symbol == null || symbol.isBlank() || symbol.length() > LONGEST_SYMBOL) {
                return null;
            }
            jdbc.update("""
                INSERT INTO security (user_id, symbol, name) VALUES (?, ?, ?)
                ON CONFLICT (user_id, symbol) DO NOTHING
                """, userId, symbol, cut(row.securityName()));
            return jdbc.queryForObject("SELECT id FROM security WHERE user_id = ? AND symbol = ?",
                Long.class, userId, symbol);
        }
    }

    private record Rounded(Long accountId, ParsedMovement row) {
    }

    /** What tells a row from the others of its day: its words, its shares, and whether it was read. */
    private static String told(ParsedMovement row) {
        return String.join("|", row.description(), String.valueOf(row.symbol()),
            String.valueOf(row.securityName()), plain(row.quantity()), plain(row.cash()),
            row.readable() ? "" : "unreadable");
    }

    private static String cut(String name) {
        return name == null || name.length() <= 255 ? name : name.substring(0, 255);
    }

    private static String plain(BigDecimal value) {
        return value.signum() == 0 ? "0" : value.stripTrailingZeros().toPlainString();
    }
}
