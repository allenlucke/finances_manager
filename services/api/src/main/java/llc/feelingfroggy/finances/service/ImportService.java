package llc.feelingfroggy.finances.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.ParsedMovement;
import llc.feelingfroggy.finances.ai.ParsedPosition;
import llc.feelingfroggy.finances.ai.ParsedTransaction;
import llc.feelingfroggy.finances.ai.ParseResult;
import llc.feelingfroggy.finances.ai.PositionsResult;
import llc.feelingfroggy.finances.domain.Account;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.Direction;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.Holding;
import llc.feelingfroggy.finances.domain.ImportBatch;
import llc.feelingfroggy.finances.domain.ImportFormat;
import llc.feelingfroggy.finances.domain.Statement;
import llc.feelingfroggy.finances.domain.Transaction;
import llc.feelingfroggy.finances.domain.TxnSource;
import llc.feelingfroggy.finances.repo.AccountRepository;
import llc.feelingfroggy.finances.repo.HoldingRepository;
import llc.feelingfroggy.finances.repo.ImportBatchRepository;
import llc.feelingfroggy.finances.repo.SecurityRepository;
import llc.feelingfroggy.finances.repo.StatementRepository;
import llc.feelingfroggy.finances.repo.TransactionRepository;
import llc.feelingfroggy.finances.service.HistoryCoverageService.NamedGap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Turns an uploaded statement into ledger rows.
 *
 * <p>The flow follows docs/ARCHITECTURE.md: this service stores the batch, the Python service
 * parses the bytes, and this service decides what the result means and what gets persisted. The
 * parser never writes to the database and its output is never applied unchecked.
 */
@Service
public class ImportService {

    private static final Logger log = LoggerFactory.getLogger(ImportService.class);

    /**
     * How much of what the parser said is kept. A file with a thousand broken rows needs one
     * sentence and a count, not a thousand lines, and a single note is cut before it becomes a
     * paragraph. The parser's notes quote the cell they could not read — a date, an amount — and
     * nothing else from the row.
     */
    static final int MAX_WARNINGS = 50;
    static final int MAX_WARNING_LENGTH = 240;

    /** Where a PDF's marker may be, the same distance the parser looks. */
    private static final int PDF_SNIFF_BYTES = 1024;

    /** The parser's name for a history somebody put together from statements, worded as they chose. */
    private static final String SHARE_HISTORY = "share_history";

    private final CategorizationService categorizations;
    private final TransferMatcher transferMatcher;
    private final MovementService movements;
    private final LedgerDollarsService ledgerDollars;
    private final HistoryCoverageService coverage;
    private final FormerMaskService formerMasks;
    private final AiServiceClient aiService;
    private final TransactionRepository transactions;
    private final AccountRepository accounts;
    private final ImportBatchRepository batches;
    private final ImportBatchRecorder recorder;
    private final StatementRepository statements;
    private final SecurityRepository securities;
    private final HoldingRepository holdings;

    public ImportService(AiServiceClient aiService, TransactionRepository transactions,
                         AccountRepository accounts, ImportBatchRepository batches,
                         ImportBatchRecorder recorder, StatementRepository statements,
                         SecurityRepository securities, HoldingRepository holdings,
                         CategorizationService categorizations, TransferMatcher transferMatcher,
                         MovementService movements, HistoryCoverageService coverage,
                         FormerMaskService formerMasks, LedgerDollarsService ledgerDollars) {
        this.ledgerDollars = ledgerDollars;
        this.formerMasks = formerMasks;
        this.movements = movements;
        this.coverage = coverage;
        this.transferMatcher = transferMatcher;
        this.categorizations = categorizations;
        this.aiService = aiService;
        this.transactions = transactions;
        this.accounts = accounts;
        this.batches = batches;
        this.recorder = recorder;
        this.statements = statements;
        this.securities = securities;
        this.holdings = holdings;
    }

    /**
     * Chooses a parser: a PDF by its first bytes, whatever it is called, and the rest by name.
     *
     * <p>A PDF is the one format here with a marker of its own, and read as a CSV it would be
     * refused in words about columns.
     */
    public static ImportFormat formatFor(String filename, byte[] content) {
        String start = new String(content, 0, Math.min(content.length, PDF_SNIFF_BYTES),
            java.nio.charset.StandardCharsets.ISO_8859_1);
        return start.contains("%PDF-") ? ImportFormat.PDF : formatFor(filename);
    }

    /**
     * Chooses a parser from the filename alone.
     *
     * <p>Extension rather than content sniffing for the text formats: OFX and QFX are the same grammar under different
     * names, and a CSV has no reliable magic bytes to sniff for anyway. An unknown extension is
     * treated as CSV, since that is what "export to spreadsheet" produces under a dozen names.
     */
    public static ImportFormat formatFor(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase();
        if (lower.endsWith(".ofx")) {
            return ImportFormat.OFX;
        }
        if (lower.endsWith(".qfx")) {
            return ImportFormat.QFX;
        }
        if (lower.endsWith(".pdf")) {
            // Named a PDF without being one: its own parser is the one that can say so.
            return ImportFormat.PDF;
        }
        return ImportFormat.CSV;
    }

    /**
     * Imports a statement into an account, choosing the parser with {@link #formatFor(String, byte[])}.
     *
     * <p><strong>Idempotent.</strong> Re-importing an overlapping statement adds only the rows that
     * are genuinely new. Duplicates are detected on the parser's {@code dedupe_key}, which the
     * database also enforces as a unique index — so a race between two concurrent imports fails at
     * the constraint rather than double-posting.
     *
     * <p>The check deliberately includes soft-deleted rows: if a row was imported and then deleted,
     * re-importing must not resurrect it. Deleting something was a decision.
     */
    /**
     * Resolves the account a row belongs to, for exports that cover several.
     *
     * <p>Two steps, and deliberately no third. First the stable key the parser derived from the
     * institution's account number, which is exact. Failing that, the masked last four — but only
     * when it identifies exactly one account, because two accounts can share those digits and
     * guessing files a child's brokerage activity against a joint account.
     *
     * <p>When a row matches by mask alone, the key is written onto the account so every later
     * import matches exactly. The link is learned once rather than re-guessed each time.
     *
     * <p>Between the two, for one release: the key as it was computed before 2026-09-12. That
     * one was an unkeyed hash of the account number, and with the last four beside it the number
     * came back out in a fifth of a second — so the parser now keys it under a per-install secret.
     * An account linked under the old value is found by it here, re-keyed to the new one on the
     * spot, and never matched by the old value again. Remove this branch, the {@code legacyKey}
     * parameter and the wire field once every linked account has been imported once.
     */
    private Optional<Account> resolveAccount(Long userId, String accountKey, String legacyKey,
                                             String accountMask) {
        Optional<Account> byKey = accounts.findByUserIdAndExternalId(userId, accountKey);
        if (byKey.isPresent()) {
            return byKey;
        }

        if (legacyKey != null && !legacyKey.isBlank() && !legacyKey.equals(accountKey)) {
            Optional<Account> byLegacyKey = accounts.findByUserIdAndExternalId(userId, legacyKey);
            if (byLegacyKey.isPresent()) {
                Account linked = byLegacyKey.get();
                linked.setExternalId(accountKey);
                accounts.save(linked);
                log.info("Re-keyed the import link on account {}", linked.getId());
                return Optional.of(linked);
            }
        }

        List<Account> byMask = accountMask == null
            ? List.of()
            : accounts.findByUserIdAndMask(userId, accountMask);
        if (byMask.size() != 1) {
            return Optional.empty();
        }

        Account matched = byMask.getFirst();
        if (matched.getExternalId() != null && !matched.getExternalId().equals(accountKey)) {
            // The one account with these digits is already linked to a *different* institution
            // account. This is a new account that happens to share a last four — a savings beside
            // a checking is the ordinary case — and filing its rows here would post one account's
            // money to another with nothing to say so. Unlinked, so it is reported and created
            // rather than guessed. The guard on size() above only covers ambiguity among existing
            // rows; this covers the link already being spoken for.
            return Optional.empty();
        }
        if (matched.getExternalId() == null) {
            matched.setExternalId(accountKey);
            accounts.save(matched);
        }
        return Optional.of(matched);
    }

    /**
     * The earlier number of the chosen account that a file or a row names, or null (V41). Somebody said
     * the account used to end in it, and somebody chose the account, so what names it goes there. With
     * no account chosen the last four alone are not enough: another account can end in them too.
     */
    private static String earlier(Account chosen, List<String> former, String stated) {
        if (chosen == null || stated == null) {
            return null;
        }
        String now = chosen.getMask();
        if (now != null && !now.isBlank() && stated.endsWith(now)) {
            return null;
        }
        return former.stream().filter(stated::endsWith).findFirst().orElse(null);
    }

    /**
     * Whether the file names a different account from the one chosen, by the last four of each. An
     * account with no last four on record is not known to differ, and one already linked to the
     * file's own number is the same account whatever its last four were typed as. So is one that
     * used to end in what the file names.
     */
    private static boolean isForAnother(Account chosen, List<String> former, ParseResult parsed) {
        String stated = parsed.accountMask();
        String known = chosen.getMask();
        if (stated == null || known == null || !known.matches("\\d+") || stated.endsWith(known)
                || earlier(chosen, former, stated) != null) {
            return false;
        }
        String link = chosen.getExternalId();
        return link == null
            || parsed.transactions().stream()
                .noneMatch(t -> link.equals(t.accountKey()) || link.equals(t.legacyAccountKey()))
            && parsed.safeMovements().stream()
                .noneMatch(m -> link.equals(m.accountKey()) || link.equals(m.legacyAccountKey()));
    }

    @FunctionalInterface
    private interface Resolver {
        Optional<Account> of(String key, String legacyKey, String mask);
    }

    @Transactional
    public ImportOutcome importStatement(Long userId, Account account, byte[] content,
                                         String filename) {
        return importStatement(userId, account, content, filename, false);
    }

    /**
     * @param sharesOnly keep what the file says moved, and add none of its money to the ledger: the
     *     account's money is here already from another file, which words the same rows differently
     */
    @Transactional
    public ImportOutcome importStatement(Long userId, Account account, byte[] content,
                                         String filename, boolean sharesOnly) {
        ImportFormat format = formatFor(filename, content);

        // Committed in its own transaction so the record survives whatever happens next.
        Long batchId = recorder.begin(userId, account, format, filename);
        var batch = batches.findById(batchId).orElseThrow();

        ParseResult parsed;
        try {
            // An opaque handle the parser folds into its dedupe keys — it is not required to be
            // an account. For a file that names an account on every row the parser uses that
            // instead, so a placeholder here is correct rather than a fallback.
            String accountRef = account == null ? "multi" : String.valueOf(account.getId());
            parsed = switch (format) {
                case PDF -> aiService.parsePdf(content, filename, accountRef);
                case OFX, QFX -> aiService.parseOfx(content, filename, accountRef);
                default -> aiService.parseCsv(content, filename, accountRef);
            };
        } catch (RuntimeException e) {
            recorder.fail(batchId, e.getMessage());
            throw e;
        }

        if (account == null && parsed.safeMovements().stream().noneMatch(ParsedMovement::carriesAccount)
                && parsed.transactions().stream().noneMatch(ParsedTransaction::carriesAccount)) {
            // Nothing in the file says where these belong and the caller did not say either.
            // Failing is the only honest option; picking an account would be a guess about money.
            recorder.fail(batchId, "This file does not name an account, so one must be chosen.");
            throw new DomainRuleViolation("This file does not name an account, so one must be chosen.");
        }
        List<String> former = account == null ? List.of() : formerMasks.of(userId, account.getId());
        if (account != null && isForAnother(account, former, parsed)) {
            String reason = "This file says it is for an account ending in " + parsed.accountMask() + ", and "
                + account.getName() + " ends in " + account.getMask() + ". Nothing was imported. Choose the account"
                + " it belongs to, correct the last four on the Accounts screen, or, if this account used to end in "
                + parsed.accountMask() + ", add that as an earlier number on the Accounts screen.";
            recorder.fail(batchId, reason);
            throw new DomainRuleViolation(reason);
        }

        if (sharesOnly && parsed.safeMovements().isEmpty()) {
            String reason = "This file lists no shares, so there is nothing in it to import as shares only."
                + " Nothing was imported.";
            recorder.fail(batchId, reason);
            throw new DomainRuleViolation(reason);
        }
        if (!sharesOnly && SHARE_HISTORY.equals(parsed.sourceFormat()) && countsAgain(account, parsed)) {
            String reason = account.getName() + " already has money on record for the days in this file, from"
                + " somewhere else. Adding this file's would count it twice, so nothing was imported. Import it as"
                + " shares only: its shares and prices are kept, and no transactions are added.";
            recorder.fail(batchId, reason);
            throw new DomainRuleViolation(reason);
        }

        int applied = 0;
        int duplicates = 0;
        var newRows = new java.util.ArrayList<Transaction>();

        // Accounts the file names that this system does not have yet, keyed so each is reported
        // once with the institution's own name — enough for the caller to offer to create them
        // rather than asking a person to type account digits they would have to look up.
        var unlinked = new java.util.LinkedHashMap<String, UnlinkedAccount>();
        // The parser's notes, plus anything this side adds (a replaced checkpoint). Declared out
        // here because they are written onto the batch after the attempt below.
        var notes = new java.util.ArrayList<String>(
            parsed.warnings() == null ? List.of() : parsed.warnings());
        // Those of them that name days no history file covers.
        var named = new ArrayList<NamedGap>();

        // Where a row or a balance goes that names an account. An earlier number of the chosen one is
        // that account, and its import link is left alone: it belongs to the number it has now.
        var earlierNamed = new java.util.TreeSet<String>();
        if (parsed.transactions().stream().noneMatch(ParsedTransaction::carriesAccount)
                && earlier(account, former, parsed.accountMask()) != null) {
            earlierNamed.add(earlier(account, former, parsed.accountMask()));
        }
        Resolver owners = (key, legacyKey, mask) -> {
            // The link first, as for any row: it is the whole number and not four digits of it.
            var linked = accounts.findByUserIdAndExternalId(userId, key);
            String old = linked.isPresent() ? null : earlier(account, former, mask);
            if (old == null) {
                return resolveAccount(userId, key, legacyKey, mask);
            }
            earlierNamed.add(old);
            return Optional.of(account);
        };

        // Everything from here to the flush is one attempt. If any of it fails the batch is marked
        // failed with a reason — in its own transaction, so the record survives the rollback —
        // and nothing from the file is kept. Before this, only the parser call was guarded: a row
        // that violated a constraint rolled the whole import back and left the batch PENDING with
        // no error, which is the one state the recorder promises never to leave behind.
        try {
        // A file for one account, uploaded to an account the person chose and never linked: their
        // choice IS the link. This used to be ignored — the file was refused as "not set up yet"
        // while the account they had picked sat there — unless they had also typed the last four.
        // An account already linked, or whose digits differ, still wins over the choice.
        var fileKeys = parsed.transactions().stream().filter(ParsedTransaction::carriesAccount)
            .map(ParsedTransaction::accountKey).distinct().toList();
        Account checkpointOwner = account;
        if (fileKeys.size() == 1 && parsed.transactions().stream().allMatch(ParsedTransaction::carriesAccount)) {
            var first = parsed.transactions().getFirst();
            var owner = owners.of(first.accountKey(), first.legacyAccountKey(), first.accountMask());
            if (owner.isEmpty() && account != null && account.getExternalId() == null
                    && (account.getMask() == null || account.getMask().isBlank()
                        || account.getMask().equals(first.accountMask()))) {
                account.setExternalId(first.accountKey());
                // Unless it is what another account used to end in: a number belongs to one account.
                if (first.accountMask() != null && formerMasks.holder(userId, first.accountMask()) == null) {
                    account.setMask(first.accountMask());
                }
                accounts.save(account);
                notes.add("Linked this file's account to " + account.getName()
                    + ". Later files for it will match on their own.");
                owner = Optional.of(account);
            }
            // The closing balance goes where the rows go. It was recorded on the chosen account
            // even when the rows were refused or belonged to another one.
            checkpointOwner = owner.orElse(null);
        }
        int completedNames = 0;
        int alike = 0;
        var seen = new java.util.HashMap<String, Integer>();
        // The accounts this file has something to say about, by id.
        var spokenFor = new java.util.TreeMap<Long, Account>();
        for (var row : sharesOnly ? List.<ParsedTransaction>of() : parsed.transactions()) {
            // A row that names its own account wins over whatever the caller nominated: a brokerage
            // history spans accounts, and applying all of it to one would be silently wrong.
            Account target = account;
            if (row.carriesAccount()) {
                var resolved = owners.of(row.accountKey(), row.legacyAccountKey(), row.accountMask());
                if (resolved.isEmpty()) {
                    // Skipped rather than filed against a fallback account. An unimported row is
                    // visible and fixable; a row on the wrong account is neither.
                    unlinked.merge(row.accountKey(),
                        new UnlinkedAccount(row.accountKey(), row.accountMask(), row.accountName(), 1),
                        UnlinkedAccount::plusOne);
                    continue;
                }
                target = resolved.get();
            }
            if (target == null) {
                continue;
            }
            spokenFor.put(target.getId(), target);

            // The API computes the identity; the parser's dedupe_key is not read. See
            // TransactionService.dedupeKey for why there is exactly one implementation.
            String dedupeKey = TransactionService.dedupeKey(target.getId(), row.transactionDate(),
                row.amount(), row.description(), row.externalId());
            if (row.externalId() == null || row.externalId().isBlank()) {
                int occurrence = seen.merge(dedupeKey, 1, Integer::sum);
                if (occurrence > 1) {
                    dedupeKey = TransactionService.dedupeKey(target.getId(), row.transactionDate(),
                        row.amount(), row.description(), null, occurrence);
                }
            }

            // Includes soft-deleted rows on purpose — see the note above.
            var known = transactions.findByAccountIdAndDedupeKey(target.getId(), dedupeKey);
            if (known.isPresent() && known.get().getSource() == TxnSource.MANUAL) {
                // The bank has this row under this key. A correction may change the row's own key
                // later, and the next overlapping file must still find it.
                transactions.keepBankKey(userId, known.get().getId(), dedupeKey);
            } else if (known.isEmpty()) {
                known = transactions.findByBankKey(userId, dedupeKey);
            }
            if (known.isPresent()) {
                if (known.get().completeDescription(row.description(), row.merchant())) {
                    transactions.save(known.get());
                    completedNames++;
                }
                duplicates++;
                continue;
            }

            Direction direction = Direction.DEBIT.code().equals(row.direction())
                ? Direction.DEBIT : Direction.CREDIT;
            if (format == ImportFormat.PDF && transactions.existsLikeIt(target.getId(), row.amount(),
                    direction, row.postedDate() == null ? List.of(row.transactionDate())
                        : List.of(row.transactionDate(), row.postedDate()), batchId)) {
                alike++;
            }

            var transaction = new Transaction(userId, target, row.transactionDate(), row.amount(),
                direction, row.description(), dedupeKey);
            transaction.setPostedDate(row.postedDate());
            transaction.setMerchant(row.merchant());
            transaction.setExternalId(row.externalId());
            transaction.setSource(TxnSource.FILE_IMPORT);
            transaction.setSourceType(row.sourceType());
            transaction.setImportBatch(batch);

            // Inside a retirement account nothing is household income or spending: a contribution
            // was already counted in the paycheck, and a dividend or a plan fee stays in the plan.
            boolean insideRetirement = target.getAccountType()
                == llc.feelingfroggy.finances.domain.AccountType.RETIREMENT;
            if (row.isProbableTransfer() || insideRetirement) {
                // The file itself said this is a payment rather than a purchase. Marking it as a
                // transfer keeps it out of spending totals — the budget was charged when the
                // purchase happened, and counting the payment too would double-charge it. The
                // other side is not known from one statement, so transferAccountId stays null
                // until M5 matches the pair.
                //
                // A refund (row.isProbableRefund) is deliberately NOT handled here. It arrives as
                // an ordinary credit and lands in the review queue, where it can be categorized
                // against what it refunds. Treating it as a transfer made it uncategorizable by
                // CHECK constraint, and the category it refunded stayed overcharged for good.
                transaction.markAsTransfer(null);
            }

            transactions.save(transaction);
            newRows.add(transaction);
            applied++;
        }

        // What the file says moved, shares as well as cash, beside the ledger and never in it. The
        // same file again finds every one of them here already, and adds what an earlier import of it
        // did not keep.
        var keeper = movements.keeper(userId, batchId);
        for (var row : parsed.safeMovements()) {
            var owner = row.carriesAccount()
                ? owners.of(row.accountKey(), row.legacyAccountKey(), row.accountMask())
                : Optional.ofNullable(account);
            if (owner.isPresent()) {
                keeper.keep(owner.get().getId(), row);
                spokenFor.put(owner.get().getId(), owner.get());
            } else {
                // Already named by its transactions, unless shares are all it moved.
                unlinked.putIfAbsent(row.accountKey(),
                    new UnlinkedAccount(row.accountKey(), row.accountMask(), row.accountName(), 1));
            }
        }
        if (account != null) {
            // Only a history that names no account has these, so they are the chosen account's.
            parsed.safeRoundedToZero().forEach(row -> keeper.leaveOut(account.getId(), row));
        }
        int moved = keeper.finish();
        if (moved > 0) {
            notes.add("Kept " + moved + (moved == 1 ? " movement" : " movements")
                + " of shares and cash, to work out what these accounts held on past days.");
        }
        if (keeper.valued() > 0) {
            notes.add("Filled in what the shares were worth on " + keeper.valued()
                + (keeper.valued() == 1 ? " movement" : " movements") + " already here.");
        }

        if (keeper.healed() > 0) {
            notes.add("Removed " + keeper.healed() + (keeper.healed() == 1 ? " movement" : " movements")
                + " an earlier import could not read. The file shows " + (keeper.healed() == 1 ? "its" : "their")
                + " shares as 0 because they were rounded.");
        }

        if (keeper.replaced() > 0) {
            notes.add((keeper.replaced() == 1 ? "1 movement was" : keeper.replaced() + " movements were")
                + " here from an earlier import that read " + (keeper.replaced() == 1 ? "its row" : "their rows")
                + " another way. " + (keeper.replaced() == 1 ? "It was" : "They were")
                + " taken out, so no row is counted twice.");
        }

        if (parsed.covers() != null) {
            coverage.record(userId, batchId, spokenFor.keySet(), parsed.covers());
            var gaps = coverage.gaps(userId);
            spokenFor.values().forEach(owner -> gaps.getOrDefault(owner.getId(), List.of()).forEach(gap ->
                named.add(NamedGap.of(owner.getId(), owner.getName(), gap, "No history file for " + owner.getName()
                    + " covers " + gap.days() + ". " + gap.advice()))));
            // First, so a file with many notes of its own cannot push it past the limit.
            notes.addAll(0, named.stream().map(NamedGap::note).toList());
        }

        if (sharesOnly) {
            // First of what is said: it is the answer to what was asked for.
            notes.addAll(0, sharesOnly(account, owners, parsed, spokenFor,
                moved + keeper.valued() > 0));
        }

        for (String old : earlierNamed) {
            // Second: a PDF's first line says whether it adds up.
            notes.add(Math.min(1, notes.size()), "This file names the earlier number " + old
                + ", which you said this account used to have.");
        }

        if (alike > 0) {
            // Said and not skipped: two real purchases can share a day and an amount, and a row
            // left out on a resemblance is money missing with nothing to show it.
            notes.add(Math.min(1, notes.size()), alike + (alike == 1 ? " row was" : " rows were")
                + " added with the same date and amount as one already here from another file or typed"
                + " by hand. A PDF words a purchase differently, so check for doubles.");
        }

        if (completedNames > 0) {
            notes.add("Filled in the full description on " + completedNames
                + " transaction" + (completedNames == 1 ? "" : "s") + " already here.");
        }

        // Suggest categories for what just arrived (M3a): the person's own history first, then
        // the rules. Confident ones are applied; the rest wait in the review queue with a reason.
        // The categorizer being down is a note on the import, never a failed import.
        if (!newRows.isEmpty()) {
            var outcome = categorizations.suggestFor(userId, newRows);
            notes.addAll(outcome.notes());
            batch.setCategorizationCounts(outcome.applied(),
                outcome.suggested() - outcome.applied() - outcome.transfers());
            transactions.flush();
            transferMatcher.match(userId);
            batch.setTransfersMarked((int) newRows.stream().filter(Transaction::isTransfer).count());
        }

        // A checkpoint belongs to one account. A single-account file's summary goes against the
        // nominated account; a multi-statement file names each summary's account by the same key
        // its rows carry, and it is recorded against whichever account those rows resolved to —
        // an account the file named but this system lacks gets no checkpoint, as it got no rows.
        if (!sharesOnly && checkpointOwner != null && parsed.statement() != null
                && parsed.statement().closingBalance() != null) {
            recordStatement(userId, checkpointOwner, batch, parsed.statement(), notes);
        }
        for (var summary : sharesOnly ? List.<ParseResult.StatementSummary>of() : parsed.perAccountStatements()) {
            if (summary.closingBalance() == null || summary.accountKey() == null) {
                continue;
            }
            owners.of(summary.accountKey(), null, summary.accountMask())
                .ifPresent(owner -> recordStatement(userId, owner, batch, summary, notes));
        }

        // Force the inserts now. A unique-index or NOT NULL violation otherwise surfaces at
        // commit, after this method has returned — past the catch below, and after the batch had
        // already been committed as APPLIED in a transaction of its own.
        transactions.flush();
        } catch (RuntimeException e) {
            recorder.fail(batchId, reasonFor(e));
            throw e;
        }

        if (!unlinked.isEmpty()) {
            String names = unlinked.values().stream()
                .map(UnlinkedAccount::describe)
                .collect(java.util.stream.Collectors.joining(", "));
            batch.setError(notSetUp(unlinked.size(), names));
        }
        // What the parser could not read, kept with the batch and shown. These used to be counted
        // into the log line below and dropped, so a file that lost rows to a bad date looked
        // exactly like one that did not. A replaced checkpoint is noted here too.
        batch.setWarnings(bounded(notes));
        // Completed in THIS transaction, so the APPLIED status and its counts commit with the
        // rows they describe — or roll back with them. The recorder's REQUIRES_NEW completion
        // committed first, so a commit failure left a batch claiming rows that did not exist.
        int rows = sharesOnly ? parsed.safeMovements().size() : parsed.transactions().size();
        var completed = markApplied(batch, rows, applied, duplicates);

        // Counts only. docs/SECURITY.md keeps descriptions, amounts and account identifiers out of
        // the log.
        log.info("import batch={} rows={} applied={} duplicates={} warnings={}",
            batch.getId(), rows, applied, duplicates,
            parsed.warnings() == null ? 0 : parsed.warnings().size());

        return new ImportOutcome(completed, List.copyOf(unlinked.values()), named, sharesOnly);
    }

    /** Whether the account has money in the file's days that is not the file's own rows from before. */
    private boolean countsAgain(Account account, ParseResult parsed) {
        if (parsed.transactions().isEmpty()) {
            return false;
        }
        var seen = new java.util.HashMap<String, Integer>();
        var keys = parsed.transactions().stream().map(row -> {
            String key = TransactionService.dedupeKey(account.getId(), row.transactionDate(), row.amount(),
                row.description(), row.externalId());
            int occurrence = seen.merge(key, 1, Integer::sum);
            return occurrence == 1 ? key : TransactionService.dedupeKey(account.getId(), row.transactionDate(),
                row.amount(), row.description(), null, occurrence);
        }).toList();
        var days = parsed.transactions().stream().map(ParsedTransaction::transactionDate).sorted().toList();
        return ledgerDollars.hasOther(account.getId(), days.getFirst(), days.getLast(), keys);
    }

    /** What an import of shares only did, and whether the money it left alone is the same money. */
    private List<String> sharesOnly(Account chosen, Resolver owners, ParseResult parsed,
                                    java.util.Map<Long, Account> spokenFor, boolean anythingNew) {
        var dollars = new java.util.HashMap<Long, List<LedgerDollarsService.Dollars>>();
        if (parsed.safeMovements().stream().anyMatch(m -> m.flow() != null)) {
            parsed.safeMovements().forEach(m -> ownerOf(chosen, owners, m.carriesAccount(), m.accountKey(),
                m.legacyAccountKey(), m.accountMask()).ifPresent(owner -> dollars.computeIfAbsent(owner.getId(),
                    k -> new ArrayList<>()).add(LedgerDollarsService.Dollars.of(m))));
        } else {
            parsed.transactions().forEach(t -> ownerOf(chosen, owners, t.carriesAccount(), t.accountKey(),
                t.legacyAccountKey(), t.accountMask()).ifPresent(owner -> dollars.computeIfAbsent(owner.getId(),
                    k -> new ArrayList<>()).add(LedgerDollarsService.Dollars.of(t))));
        }
        var here = new ArrayList<String>();
        var notHere = new ArrayList<String>();
        var compared = new ArrayList<String>();
        spokenFor.values().forEach(owner -> {
            var result = ledgerDollars.compare(owner.getId(), owner.getName(),
                dollars.getOrDefault(owner.getId(), List.of()));
            (result.known() ? here : notHere).add(owner.getName());
            compared.addAll(result.notes());
        });
        var said = new ArrayList<String>();
        if (!spokenFor.isEmpty()) {
            said.add((anythingNew ? "Shares and prices were recorded."
                : "Every share movement in this file was here already.") + " No transactions were added"
                + (here.isEmpty() ? "." : notHere.isEmpty() && here.size() == 1
                    ? ", because this account's money is already here from another file."
                    : ", because the money is already here from another file for " + String.join(", ", here) + "."));
        }
        if (!notHere.isEmpty()) {
            said.add("The ledger has no money for " + String.join(", ", notHere) + " in the months this file covers,"
                + " so there was nothing to compare its dollars with.");
        }
        said.addAll(compared);
        return said;
    }

    private static Optional<Account> ownerOf(Account chosen, Resolver owners, boolean carries, String key,
                                             String legacyKey, String mask) {
        return carries ? owners.of(key, legacyKey, mask) : Optional.ofNullable(chosen);
    }

    /**
     * Imports a brokerage positions export as a holdings snapshot.
     *
     * <p>Deliberately separate from {@link #importStatement}: a positions file contains no money
     * movements, so nothing here touches the ledger. Forcing a snapshot into the transaction model
     * would invent money movements that never happened — docs/DOMAIN.md is explicit about it.
     *
     * <p><strong>Idempotent by snapshot.</strong> The key is (account, security, as_of), so
     * re-importing the same file updates each position rather than adding a second copy, while a
     * file downloaded on a later date lands as a new snapshot and the old one is kept. That is what
     * gives a position any history at all — the file itself has none.
     *
     * <p>No account is nominated, because every row names its own. Rows whose account does not
     * exist here are collected and reported rather than filed against a guess.
     */
    @Transactional
    public ImportOutcome importPositions(Long userId, byte[] content, String filename) {
        Long batchId = recorder.begin(userId, null, ImportFormat.CSV, filename);
        var batch = batches.findById(batchId).orElseThrow();

        PositionsResult parsed;
        try {
            parsed = aiService.parsePositions(content, filename);
        } catch (RuntimeException e) {
            recorder.fail(batchId, e.getMessage());
            throw e;
        }

        if (parsed.asOf() == null) {
            // Without a date the snapshot cannot be keyed, and every later import would overwrite
            // this one instead of accumulating beside it. Refusing beats silently losing history.
            recorder.fail(batchId, "This file carries no 'as of' date, so the snapshot cannot be dated.");
            throw new DomainRuleViolation(
                "This file carries no 'as of' date, so the snapshot cannot be dated.");
        }

        int applied = 0;
        int updated = 0;
        var unlinked = new java.util.LinkedHashMap<String, UnlinkedAccount>();

        try {
        for (var row : parsed.positions()) {
            var resolved = resolveAccount(userId, row.accountKey(), row.legacyAccountKey(),
                row.accountMask());
            if (resolved.isEmpty()) {
                unlinked.merge(row.accountKey(),
                    new UnlinkedAccount(row.accountKey(), row.accountMask(), row.accountName(), 1),
                    UnlinkedAccount::plusOne);
                continue;
            }
            var account = resolved.get();
            var security = findOrCreateSecurity(userId, row);

            var existing = holdings.findSnapshot(account.getId(), security.getId(), parsed.asOf());
            var holding = existing.orElseGet(
                () -> new Holding(userId, account, security, parsed.asOf(), row.currentValue()));

            holding.setMarketValue(row.currentValue());
            holding.setQuantity(row.quantity());
            holding.setLastPrice(row.lastPrice());
            holding.setCostBasis(row.costBasisTotal());
            holding.setAverageCost(row.averageCostBasis());
            holding.setTotalGainLoss(row.totalGainLoss());
            holding.setImportBatch(batch);
            holdings.save(holding);

            if (existing.isPresent()) {
                updated++;
            } else {
                applied++;
            }
        }
        holdings.flush();
        } catch (RuntimeException e) {
            recorder.fail(batchId, reasonFor(e));
            throw e;
        }

        if (!unlinked.isEmpty()) {
            String names = unlinked.values().stream()
                .map(UnlinkedAccount::describe)
                .collect(java.util.stream.Collectors.joining(", "));
            batch.setError(notSetUp(unlinked.size(), names));
        }
        batch.setWarnings(bounded(parsed.warnings()));
        var completed = markApplied(batch, parsed.positions().size(), applied, updated);

        // Counts only — docs/SECURITY.md keeps holdings, values and account identifiers out of the log.
        log.info("positions batch={} rows={} new={} updated={} asOf={}",
            batch.getId(), parsed.positions().size(), applied, updated, parsed.asOf());

        return new ImportOutcome(completed, List.copyOf(unlinked.values()), List.of(), false);
    }

    /** The parser's notes, cut to what a person can read and a row can hold. */
    static List<String> bounded(List<String> warnings) {
        if (warnings == null || warnings.isEmpty()) {
            return List.of();
        }
        var kept = new java.util.ArrayList<String>();
        for (String warning : warnings.stream().limit(MAX_WARNINGS).toList()) {
            String line = warning == null ? "" : warning.replace('\n', ' ').strip();
            kept.add(line.length() > MAX_WARNING_LENGTH
                ? line.substring(0, MAX_WARNING_LENGTH - 1) + "…"
                : line);
        }
        if (warnings.size() > MAX_WARNINGS) {
            kept.add("…and " + (warnings.size() - MAX_WARNINGS) + " more");
        }
        return List.copyOf(kept);
    }

    private static String notSetUp(int accounts, String names) {
        return (accounts == 1 ? "1 account in this file is not set up yet: "
                : accounts + " accounts in this file are not set up yet: ") + names
            + (accounts == 1 ? ". Nothing was guessed. Create it and import again."
                : ". Nothing was guessed. Create them and import again.");
    }

    /** Marks the batch applied in the caller's transaction, so status commits with the rows. */
    private ImportBatch markApplied(ImportBatch batch, int rowCount, int applied, int duplicates) {
        batch.setRowCount(rowCount);
        batch.setAppliedCount(applied);
        batch.setDuplicateCount(duplicates);
        batch.setStatus(llc.feelingfroggy.finances.domain.ImportStatus.APPLIED);
        batch.setCompletedAt(java.time.Instant.now());
        return batches.save(batch);
    }

    /**
     * What to record on a failed batch. The user reads this in import history.
     *
     * <p>Our own rule violations carry a sentence written for a person. Anything else — a
     * constraint name, a SQL fragment, a driver message — is logged and replaced, because
     * docs/SECURITY.md keeps schema detail and row content out of anything a client sees.
     */
    private static String reasonFor(RuntimeException e) {
        if (e instanceof DomainRuleViolation && e.getMessage() != null) {
            return e.getMessage();
        }
        if (e instanceof org.springframework.dao.DataIntegrityViolationException) {
            log.warn("Import refused by a database constraint", e);
            return "A row in this file violated a data rule. Nothing from it was saved.";
        }
        log.warn("Import failed", e);
        return "The import failed before any rows were saved.";
    }

    /**
     * Finds the instrument, creating it the first time it is seen.
     *
     * <p>One row per symbol per user, shared across accounts, so "how much of this do I hold in
     * total" is answerable. The name is refreshed on later imports because an export can carry a
     * fuller description than the one that created the row.
     */
    private llc.feelingfroggy.finances.domain.Security findOrCreateSecurity(Long userId,
                                                                           ParsedPosition row) {
        var existing = securities.findByUserIdAndSymbol(userId, row.symbol());
        if (existing.isPresent()) {
            var security = existing.get();
            if (row.description() != null && !row.description().isBlank()) {
                security.setName(row.description());
            }
            return securities.save(security);
        }
        return securities.save(new llc.feelingfroggy.finances.domain.Security(
            userId, row.symbol(), row.description(), classify(row), row.isCash()));
    }

    /**
     * A coarse instrument type, from what the export actually tells us.
     *
     * <p>Deliberately shallow. A positions file does not say whether something is an ETF or an
     * index fund, and guessing from the ticker would be inventing data — {@code unknown} is honest
     * and can be corrected later, whereas a confident wrong classification would not be noticed.
     */
    private static String classify(ParsedPosition row) {
        if (row.isCash()) {
            // The parser decides cash by symbol; money-market sweeps and dollar lines both land here.
            return row.quantity() == null ? "cash" : "money_market";
        }
        return "unknown";
    }

    /**
     * Records the statement's closing balance as a reconciliation checkpoint.
     *
     * <p>One per account per period end ({@code ux_statement_period}). Re-importing the same
     * statement finds the checkpoint already there and leaves it; a re-import whose balances
     * <em>differ</em> replaces it and says so in the batch's notes. Before this, a checkpoint was
     * permanent: the parser once read a same-date export backwards and stored the wrong balances,
     * and no corrected re-import could ever put that right. The parser now emits balances only
     * when the file's own running balances add up, which is what makes the newer figure the one
     * to trust.
     */
    private void recordStatement(Long userId, Account account, ImportBatch batch,
                                 ParseResult.StatementSummary summary, List<String> notes) {
        if (summary.periodEnd() == null) {
            return;
        }
        boolean pdf = batch.getSourceFormat() == ImportFormat.PDF;
        var existing = statements.findByAccountIdAndPeriodEnd(account.getId(), summary.periodEnd());
        if (existing.isPresent()) {
            var current = existing.get();
            if ("manual".equals(current.getSource())) {
                // The bank's own figure replaces one typed in by hand for the same date.
                current.setSource("import");
                current.setClosingBalance(summary.closingBalance());
                current.setOpeningBalance(summary.openingBalance());
                current.setPeriodStart(startOf(summary));
                current.setImportBatch(batch);
                statements.save(current);
                return;
            }
            boolean sameClosing = current.getClosingBalance().compareTo(summary.closingBalance()) == 0;
            boolean sameOpening = java.util.Objects.equals(
                current.getOpeningBalance() == null ? null : current.getOpeningBalance().stripTrailingZeros(),
                summary.openingBalance() == null ? null : summary.openingBalance().stripTrailingZeros());
            if (sameClosing && sameOpening) {
                return;
            }
            if (sameClosing) {
                // A month's statement after a file covering the quarter: the same end, and a
                // different beginning.
                notes.add("The checkpoint for " + account.getName() + " for the period ending "
                    + Dates.date(summary.periodEnd()) + " now starts on "
                    + Dates.date(startOf(summary)) + ", as this file says.");
            } else {
                notes.add("Replaced the checkpoint for " + account.getName() + " for the period ending "
                    + Dates.date(summary.periodEnd()) + ": closing balance was " + current.getClosingBalance()
                    + ", now " + summary.closingBalance() + (pdf
                        ? ", the balance printed on this statement."
                        : ". This file's running balances add up; "
                            + "the earlier figure came from a file read the wrong way round."));
            }
            current.setClosingBalance(summary.closingBalance());
            current.setOpeningBalance(summary.openingBalance());
            current.setPeriodStart(startOf(summary));
            current.setImportBatch(batch);
            current.setReconciledAt(null);
            statements.save(current);
            return;
        }

        var statement = new Statement(userId, account,
            startOf(summary), summary.periodEnd(), summary.closingBalance());
        // Without this, reconciliation can only sum the account's whole history against the
        // closing balance — which reports a large, spurious difference for any account not
        // imported from the day it opened. See v_statement_reconciliation.
        statement.setOpeningBalance(summary.openingBalance());
        statement.setImportBatch(batch);
        statements.save(statement);
    }

    private static java.time.LocalDate startOf(ParseResult.StatementSummary summary) {
        return summary.periodStart() == null ? summary.periodEnd() : summary.periodStart();
    }

    /**
     * What an import did, and what it could not do.
     *
     * <p>Returned rather than parked on a {@code ThreadLocal} for the controller to collect
     * afterwards, which is how it used to work. That value was set and never removed, so on a
     * pooled request thread it outlived the request that wrote it — stale on the next read, and a
     * tenant leak the moment there is a second user. A return value has none of those properties.
     *
     * @param batch the completed batch row
     * @param unlinked accounts the file names that do not exist here; empty when everything landed
     * @param gaps days no history file covers for an account in this file, each with the warning that names it
     * @param sharesOnly the file's money was left alone, as asked, and its rows are its movements
     */
    public record ImportOutcome(ImportBatch batch, List<UnlinkedAccount> unlinked, List<NamedGap> gaps,
                                boolean sharesOnly) {
    }

    /**
     * An account a file refers to that does not exist here yet.
     *
     * @param key the parser's one-way hash of the account number — the stable link, stored on the
     *     account so later imports match without anyone handling the number
     * @param mask last four digits, for a human to recognise it by
     * @param name the institution's own name for it
     */
    public record UnlinkedAccount(String key, String mask, String name, int transactionCount) {
        UnlinkedAccount plusOne(UnlinkedAccount ignored) {
            return new UnlinkedAccount(key, mask, name, transactionCount + 1);
        }

        String describe() {
            return (name == null || name.isBlank() ? "account" : name)
                + " (ending " + (mask == null ? "?" : mask) + ")";
        }
    }

    public List<ImportBatch> recent(Long userId) {
        return batches.findByUserIdOrderByStartedAtDesc(userId);
    }
}
