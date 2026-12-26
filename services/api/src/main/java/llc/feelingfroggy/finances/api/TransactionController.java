package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import llc.feelingfroggy.finances.domain.Account;
import llc.feelingfroggy.finances.domain.Categorization;
import llc.feelingfroggy.finances.domain.Direction;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.Transaction;
import llc.feelingfroggy.finances.repo.AccountRepository;
import llc.feelingfroggy.finances.repo.CategorizationRepository;
import llc.feelingfroggy.finances.repo.CategoryRepository;
import llc.feelingfroggy.finances.repo.TransactionRepository;
import llc.feelingfroggy.finances.service.CategorizationService;
import llc.feelingfroggy.finances.service.TransactionService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/transactions")
public class TransactionController {

    private final TransactionRepository transactions;
    private final TransactionService service;
    private final AccountRepository accounts;
    private final CategoryRepository categories;
    private final CurrentUser currentUser;
    private final java.time.Clock clock;
    private final CategorizationRepository categorizationRepo;
    private final CategorizationService categorizationService;
    private final llc.feelingfroggy.finances.repo.LedgerEntityRepository entities;

    public TransactionController(TransactionRepository transactions, TransactionService service,
                                 AccountRepository accounts, CategoryRepository categories,
                                 CurrentUser currentUser, java.time.Clock clock,
                                 CategorizationRepository categorizationRepo,
                                 CategorizationService categorizationService,
                                 llc.feelingfroggy.finances.repo.LedgerEntityRepository entities) {
        this.entities = entities;
        this.transactions = transactions;
        this.service = service;
        this.accounts = accounts;
        this.categories = categories;
        this.currentUser = currentUser;
        this.clock = clock;
        this.categorizationRepo = categorizationRepo;
        this.categorizationService = categorizationService;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public Page<TransactionView> list(
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to,
            @RequestParam(required = false) Long accountId,
            @RequestParam(required = false) Long categoryId,
            @RequestParam(defaultValue = "false") boolean uncategorized,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {

        // The configured zone, not the container's UTC — see ClockConfig.
        LocalDate start = from == null ? LocalDate.now(clock).withDayOfMonth(1) : from;
        LocalDate end = to == null ? LocalDate.now(clock) : to;

        return transactions
            .findInRange(currentUser.id(), start, end, accountId, categoryId, uncategorized, likeText(q),
                PageRequest.of(page, Math.min(size, 200)))
            .map(TransactionView::of);
    }

    /** Uncategorized, non-transfer rows awaiting a decision, each with its open suggestion if any. */
    @GetMapping("/review")
    @Transactional(readOnly = true)
    public Page<TransactionView> review(@RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "50") int size) {
        var rows = transactions.findNeedingReview(currentUser.id(), PageRequest.of(page, Math.min(size, 200)));
        var ids = rows.getContent().stream().map(Transaction::getId).toList();
        var open = new java.util.HashMap<Long, Categorization>();
        if (!ids.isEmpty()) {
            for (var c : categorizationRepo.findOpenForAll(ids)) {
                open.put(c.getTransaction().getId(), c);
            }
        }
        return rows.map(t -> TransactionView.of(t, SuggestionView.of(open.get(t.getId()))));
    }

    /** Ask for suggestions on everything waiting in the queue, now. */
    @PostMapping("/suggest")
    @Transactional
    public CategorizationService.Outcome suggest() {
        return categorizationService.suggestUncategorized(currentUser.id());
    }

    /** How the suggestions have done, from what a person decided. */
    @GetMapping("/categorization-stats")
    @Transactional(readOnly = true)
    public CategorizationService.Stats categorizationStats() {
        return categorizationService.stats(currentUser.id());
    }

    /**
     * Manual entry — the only way transactions arrive until M2 lands file import.
     *
     * <p>A transfer writes <strong>both</strong> legs (see
     * {@link TransactionService#recordTransfer}), so paying a card actually reduces what the card
     * says you owe. Import stays single-sided, because there each statement supplies its own side.
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public List<TransactionView> create(@Valid @RequestBody CreateTransaction request) {
        Long userId = currentUser.id();
        var account = accounts.findByIdAndUserId(request.accountId(), userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown account"));

        if (Boolean.TRUE.equals(request.transfer())) {
            if (request.transferAccountId() == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A transfer needs transferAccountId: both accounts are recorded");
            }
            var other = accounts.findByIdAndUserId(request.transferAccountId(), userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unknown transfer account"));

            return service.recordTransfer(userId, account, other, request.transactionDate(),
                    request.amount(), request.direction(), request.description())
                .stream().map(TransactionView::of).toList();
        }

        var category = request.categoryId() == null ? null
            : categories.findByIdAndUserId(request.categoryId(), userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unknown category"));

        return List.of(TransactionView.of(service.record(userId, account, request.transactionDate(),
            request.amount(), request.direction(), request.description(), category)));
    }

    /**
     * Corrects the date, amount or description of a row entered by hand. A field left out stays as
     * it is. An imported row, and one side of a two-sided transfer, are refused in a sentence; so
     * is a change that would make the row identical to another on the account (409, as in
     * {@link #create}).
     */
    @PutMapping("/{id}")
    @Transactional
    public TransactionView correct(@PathVariable Long id, @RequestBody CorrectTransaction request) {
        var transaction = transactions.findLive(id, currentUser.id())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return TransactionView.of(service.correct(transaction, request.transactionDate(), request.amount(),
            request.description()));
    }

    /** Null leaves a field as it is. */
    public record CorrectTransaction(LocalDate transactionDate, BigDecimal amount, String description) {
    }

    /** Recategorize. Rejected for transfers by the domain, which the handler turns into a 422. */
    @PutMapping("/{id}/category")
    @Transactional
    public TransactionView categorize(@PathVariable Long id,
                                      @Valid @RequestBody Categorize request) {
        Long userId = currentUser.id();
        var transaction = transactions.findLive(id, userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        var chosen = request.categoryId() == null ? null
            : categories.findByIdAndUserId(request.categoryId(), userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unknown category"));
        transaction.setCategory(chosen);
        // The person's decision is the training signal: it resolves the suggestion, if there was one.
        categorizationService.resolved(transaction, chosen);

        return TransactionView.of(transactions.save(transaction));
    }

    /**
     * Marks a row as a transfer, or says it is not one after all.
     *
     * <p>Marking clears the category, because a transfer is never spending. Un-marking is for a
     * row that was called a transfer wrongly, and only a single-sided row can be un-marked — see
     * {@link Transaction#clearTransfer()}, whose refusal the handler turns into a 422.
     */
    @PutMapping("/{id}/transfer")
    @Transactional
    public TransactionView setTransfer(@PathVariable Long id,
                                       @Valid @RequestBody SetTransfer request) {
        var transaction = transactions.findLive(id, currentUser.id())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (request.transfer()) {
            // Naming the other account is how a row the importer could not pair gets its other
            // side: a giving plan needs to know money left an investment account for a bank.
            Account other = null;
            if (request.transferAccountId() != null) {
                other = accounts.findByIdAndUserId(request.transferAccountId(), currentUser.id())
                    .orElseThrow(() -> new DomainRuleViolation("Unknown transfer account."));
                if (other.getId().equals(transaction.getAccount().getId())) {
                    throw new DomainRuleViolation("A transfer goes to another account, not back to its own.");
                }
            }
            transaction.markAsTransfer(other);
        } else {
            transaction.clearTransfer();
        }
        categorizationService.resolvedAsTransfer(transaction, request.transfer());
        return TransactionView.of(transactions.save(transaction));
    }

    /**
     * Books one row to a set of books other than its account's: the personal card that bought
     * something for the business. Null puts it back with its account. The money still left the
     * personal account, so balances do not move; spending does.
     */
    @PutMapping("/{id}/books")
    @Transactional
    public TransactionView setBooks(@PathVariable Long id, @RequestBody SetBooks request) {
        Long userId = currentUser.id();
        var transaction = transactions.findLive(id, userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var entity = request.ledgerEntityId() == null ? null
            : entities.findByIdAndUserId(request.ledgerEntityId(), userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown set of books"));
        if (entity != null && transaction.isTransfer()) {
            throw new llc.feelingfroggy.finances.domain.DomainRuleViolation(
                "A transfer is not spending, so it has no set of books to move to.");
        }
        boolean same = entity != null && entity.getId().equals(transaction.getAccount().getLedgerEntity().getId());
        transaction.setLedgerEntity(same ? null : entity);
        return TransactionView.of(transactions.save(transaction));
    }

    /**
     * A note on a row, and whether it is set aside to come back to. Either may be left out to
     * leave it as it is; a blank note clears it. Setting aside is refused for a row that already
     * has a category or is a transfer — there is nothing left to come back to.
     */
    @PutMapping("/{id}/note")
    @Transactional
    public TransactionView setNote(@PathVariable Long id, @RequestBody SetNote request) {
        var transaction = transactions.findLive(id, currentUser.id())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (request.note() != null) {
            transaction.setNote(request.note());
        }
        if (request.setAside() != null) {
            transaction.setAside(request.setAside());
        }
        return TransactionView.of(transactions.save(transaction));
    }

    /**
     * Splits one row across categories, replacing any split it had. The row keeps its category
     * and whatever the parts leave; an empty list undoes the split. Refusals come from
     * {@link Transaction#split} as sentences.
     */
    @PutMapping("/{id}/split")
    @Transactional
    public TransactionView split(@PathVariable Long id, @Valid @RequestBody SetSplit request) {
        Long userId = currentUser.id();
        var transaction = transactions.findLive(id, userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var parts = new java.util.ArrayList<Transaction.Part>();
        for (SplitPart part : request.parts()) {
            var category = categories.findByIdAndUserId(part.categoryId(), userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown category"));
            var books = part.ledgerEntityId() == null ? null
                : entities.findByIdAndUserId(part.ledgerEntityId(), userId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown set of books"));
            parts.add(new Transaction.Part(category, part.amount(), part.note(), books));
        }
        transaction.split(parts);
        return TransactionView.of(transactions.saveAndFlush(transaction));
    }

    public record SetSplit(@NotNull List<@Valid SplitPart> parts) {
    }

    /** @param ledgerEntityId the set of books this part counts in; null for the row's own */
    public record SplitPart(@NotNull Long categoryId, @NotNull BigDecimal amount, String note,
                            Long ledgerEntityId) {
    }

    /** One part of a split as shown: which category, how much, and the note if any. */
    public record SplitView(Long id, Long categoryId, BigDecimal amount, String note, Long ledgerEntityId) {
    }

    /** @param note null leaves it, blank clears it; @param setAside null leaves it */
    public record SetNote(String note, Boolean setAside) {
    }

    /** @param ledgerEntityId the set of books, or null for the account's own */
    public record SetBooks(Long ledgerEntityId) {
    }

    /** A typed search as a LIKE operand: lowercased, with its wildcards taken literally. */
    static String likeText(String q) {
        return q.strip().toLowerCase(java.util.Locale.ROOT)
            .replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    /**
     * Soft delete. The row stays, so its dedupe key stays claimed and re-importing the same
     * statement cannot bring it back.
     *
     * <p>Deleting one leg of a transfer removes the other too: half a transfer would make money
     * appear to leave one account without arriving anywhere.
     */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void delete(@PathVariable Long id) {
        var transaction = transactions.findLive(id, currentUser.id())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        service.softDelete(transaction);
    }

    /**
     * What has been deleted, newest first — the recycle bin.
     *
     * <p>Every other endpoint here filters deleted rows out. This one exists because a delete you
     * cannot see is not really reversible, whatever the schema supports.
     */
    @GetMapping("/deleted")
    @Transactional(readOnly = true)
    public List<TransactionView> deleted(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "100") int size) {
        return transactions.findDeletedFor(currentUser.id(), PageRequest.of(page, Math.min(size, 500)))
            .map(TransactionView::of).getContent();
    }

    /** Undo a delete. Restores every leg removed by the same delete — see TransactionService. */
    @PostMapping("/{id}/restore")
    @Transactional
    public List<TransactionView> restore(@PathVariable Long id) {
        var transaction = transactions.findDeleted(id, currentUser.id())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "No deleted transaction with that id. It may already have been restored."));
        var groupId = transaction.getTransferGroupId();
        service.restore(transaction);

        // Report every row that came back, not just the one named, so a caller undoing a transfer
        // sees both legs return rather than assuming the other is still missing.
        if (groupId == null) {
            return List.of(TransactionView.of(transaction));
        }
        return transactions.findByTransferGroupId(groupId).stream()
            .filter(leg -> !leg.isDeleted())
            .map(TransactionView::of)
            .toList();
    }

    /** @param sourceType the file's own word for the row ("Payment", "Return", "XFER"); null when it had none */
    /** An open suggestion on a review row: what, how sure, from which tier, and why. */
    public record SuggestionView(Long categoryId, String categoryName, String suggestedName,
                                 BigDecimal confidence, String method, String rationale, boolean transfer) {
        static SuggestionView of(Categorization c) {
            if (c == null) {
                return null;
            }
            return new SuggestionView(c.getSuggestedCategory() == null ? null : c.getSuggestedCategory().getId(),
                c.getSuggestedCategory() == null ? null : c.getSuggestedCategory().getName(),
                c.getSuggestedName(), c.getConfidence(), c.getMethod().code(), c.getRationale(),
                c.isSuggestedTransfer());
        }
    }

    public record TransactionView(Long id, Long accountId, Long categoryId, LocalDate transactionDate,
                                  BigDecimal amount, String direction, BigDecimal signedAmount,
                                  String description, String merchant, boolean transfer,
                                  Long transferAccountId, String transferGroupId, String source,
                                  String sourceType, SuggestionView suggestion, Long ledgerEntityId,
                                  String note, boolean setAside, List<SplitView> splits,
                                  BigDecimal remainder) {
        static TransactionView of(Transaction t) {
            return of(t, null);
        }

        static TransactionView of(Transaction t, SuggestionView suggestion) {
            return new TransactionView(t.getId(), t.getAccount().getId(),
                t.getCategory() == null ? null : t.getCategory().getId(),
                t.getTransactionDate(), t.getAmount(), t.getDirection().code(), t.signedAmount(),
                t.getDescription(), t.getMerchant(), t.isTransfer(),
                t.getTransferAccount() == null ? null : t.getTransferAccount().getId(),
                t.getTransferGroupId() == null ? null : t.getTransferGroupId().toString(),
                t.getSource().code(), t.getSourceType(), suggestion,
                t.getLedgerEntity() == null ? t.getAccount().getLedgerEntity().getId() : t.getLedgerEntity().getId(),
                t.getNote(), t.isSetAside(),
                t.getSplits().stream()
                    .map(s -> new SplitView(s.getId(), s.getCategory().getId(), s.getAmount(), s.getNote(),
                        s.getLedgerEntity() == null ? null : s.getLedgerEntity().getId())).toList(),
                t.remainder());
        }
    }

    /** @param transferAccountId optional: the account on the other side, when it is known */
    public record SetTransfer(@NotNull Boolean transfer, Long transferAccountId) {
    }

    public record CreateTransaction(
        @NotNull Long accountId,
        @NotNull LocalDate transactionDate,
        @NotNull @Positive BigDecimal amount,
        @NotNull Direction direction,
        @NotBlank String description,
        Long categoryId,
        Boolean transfer,
        Long transferAccountId) {
    }

    public record Categorize(Long categoryId) {
    }
}
