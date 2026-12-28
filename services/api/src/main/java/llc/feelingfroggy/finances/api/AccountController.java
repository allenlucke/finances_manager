package llc.feelingfroggy.finances.api;

import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.transaction.annotation.Transactional;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.repo.StatementRepository;
import llc.feelingfroggy.finances.domain.Statement;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import llc.feelingfroggy.finances.domain.Account;
import llc.feelingfroggy.finances.domain.AccountType;
import llc.feelingfroggy.finances.repo.AccountRepository;
import llc.feelingfroggy.finances.repo.LedgerEntityRepository;
import llc.feelingfroggy.finances.service.AccountHistoryService;
import llc.feelingfroggy.finances.service.FormerMaskService;
import llc.feelingfroggy.finances.service.FormerMaskService.FormerMask;
import llc.feelingfroggy.finances.service.NetWorthHistoryService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

    private final AccountRepository accounts;
    private final LedgerEntityRepository entities;
    private final JdbcTemplate jdbc;
    private final CurrentUser currentUser;
    private final StatementRepository statements;
    private final java.time.Clock clock;
    private final AccountHistoryService histories;
    private final NetWorthHistoryService worked;
    private final FormerMaskService formerMasks;

    public AccountController(AccountRepository accounts, LedgerEntityRepository entities,
                             JdbcTemplate jdbc, CurrentUser currentUser,
                             StatementRepository statements, java.time.Clock clock,
                             AccountHistoryService histories, NetWorthHistoryService worked,
                             FormerMaskService formerMasks) {
        this.formerMasks = formerMasks;
        this.worked = worked;
        this.histories = histories;
        this.statements = statements;
        this.clock = clock;
        this.accounts = accounts;
        this.entities = entities;
        this.jdbc = jdbc;
        this.currentUser = currentUser;
    }

    /** Accounts with their current balance, read from {@code v_account_balance}. */
    @GetMapping
    public List<AccountView> list() {
        var former = formerMasks.all(currentUser.id());
        return jdbc.query("""
            SELECT account_id, account_name, account_type, ledger_entity_id, currency,
                   is_active, balance, transaction_count, last_activity,
                   balance_source, balance_as_of, cost_basis, mask, owner,
                   secured_by_account_id, opened_on
            FROM v_account_balance
            WHERE user_id = ?
            ORDER BY is_active DESC, account_name
            """,
            (rs, row) -> toView(rs, former),
            currentUser.id());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public AccountView create(@Valid @RequestBody CreateAccount request) {
        Long userId = currentUser.id();
        var entity = entities.findByIdAndUserId(request.ledgerEntityId(), userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown entity"));

        var account = new Account(userId, entity, request.name(), request.accountType());
        formerMasks.checkCurrent(userId, null, request.name(), request.mask());
        account.setMask(request.mask());
        // The stable link an import reported. Setting it here means the very next import of that
        // file matches exactly, with nobody typing an account number.
        account.setExternalId(request.externalId());
        account.setOwner(request.owner());
        if (request.currency() != null) {
            account.setCurrency(request.currency());
        }
        var saved = accounts.save(account);

        return new AccountView(saved.getId(), saved.getName(), saved.getAccountType().code(),
            entity.getId(), saved.getCurrency(), saved.isActive(), BigDecimal.ZERO, 0, null,
            "transactions", null, null, saved.getMask(), saved.getOwner(), null, null,
            List.of());
    }

    /**
     * Corrects an account. Only the fields given change; its transactions and its import link stay.
     * Closing one ({@code active=false}) keeps its history and takes it off the pickers.
     */
    @PutMapping("/{id}")
    @Transactional
    public AccountView update(@PathVariable Long id, @Valid @RequestBody UpdateAccount request) {
        Long userId = currentUser.id();
        var account = accounts.findByIdAndUserId(id, userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        // Before anything is set: a query would write the half-made change first, and the database
        // would refuse it without a sentence.
        Long securedBy = securedBy(account, request);
        LocalDate openedOn = openedOn(account, request);
        earlierNumbers(account, request);
        if (request.name() != null && !request.name().isBlank()) {
            account.setName(request.name().strip());
        }
        if (request.accountType() != null) {
            account.setAccountType(request.accountType());
        }
        if (request.ledgerEntityId() != null) {
            account.setLedgerEntity(entities.findByIdAndUserId(request.ledgerEntityId(), userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown entity")));
        }
        if (request.mask() != null) {
            account.setMask(request.mask().isBlank() ? null : request.mask());
        }
        if (request.owner() != null) {
            account.setOwner(request.owner());
        }
        if (request.active() != null) {
            account.setActive(request.active());
        }
        account.setSecuredByAccountId(securedBy);
        account.setOpenedOn(openedOn);
        accounts.saveAndFlush(account);
        return get(id).getBody();
    }

    /**
     * Those taken off first, then the last four it will have, then the one added. So one request can
     * give a replaced card its new number and keep the old one.
     */
    private void earlierNumbers(Account account, UpdateAccount request) {
        Long userId = account.getUserId();
        String name = request.name() != null && !request.name().isBlank() ? request.name().strip() : account.getName();
        String mask = request.mask() == null ? account.getMask() : request.mask().isBlank() ? null : request.mask();
        if (request.removeFormerMasks() != null) {
            request.removeFormerMasks().forEach(old -> formerMasks.remove(userId, account.getId(), name, old));
        }
        if (!Objects.equals(mask, account.getMask())) {
            formerMasks.checkCurrent(userId, account.getId(), name, mask);
        }
        if (request.addFormerMask() != null) {
            formerMasks.add(userId, account.getId(), name, mask, request.addFormerMask().mask(),
                request.addFormerMask().note(), request.saidBy());
        }
    }

    /** The day it opened once the request is applied, or null. Never after something in it is on record. */
    private LocalDate openedOn(Account account, UpdateAccount request) {
        if (Boolean.TRUE.equals(request.openedNotKnown())) {
            if (request.openedOn() != null) {
                throw new DomainRuleViolation("Say the day it opened, or that nobody knows it, and not both.");
            }
            return null;
        }
        LocalDate day = request.openedOn();
        if (day == null) {
            return account.getOpenedOn();
        }
        if (day.isAfter(LocalDate.now(clock))) {
            throw new DomainRuleViolation("The day an account opened cannot be in the future.");
        }
        LocalDate first = jdbc.queryForObject(
            "SELECT first_record FROM v_account_known_since WHERE account_id = ?", LocalDate.class, account.getId());
        if (first != null && day.isAfter(first)) {
            throw new DomainRuleViolation(account.getName() + " has something on record on " + Dates.date(first)
                + ", so it cannot have opened after that. Give that day or an earlier one.");
        }
        return day;
    }

    /**
     * What the account will be secured by once the request is applied, or null. Refuses a link that
     * would not hold afterwards, from either end: an account's kind and books can change too.
     */
    private Long securedBy(Account account, UpdateAccount request) {
        String name = request.name() != null && !request.name().isBlank() ? request.name().strip() : account.getName();
        AccountType type = request.accountType() != null ? request.accountType() : account.getAccountType();
        Long books = request.ledgerEntityId() != null ? request.ledgerEntityId() : account.getLedgerEntity().getId();

        for (Account debt : accounts.findByUserIdAndSecuredByAccountIdOrderByName(account.getUserId(), account.getId())) {
            if (type.owed()) {
                throw new DomainRuleViolation(debt.getName() + " is secured by " + name + ", so " + name
                    + " cannot be a debt itself. Take that off " + debt.getName() + " first.");
            }
            if (!books.equals(debt.getLedgerEntity().getId())) {
                throw new DomainRuleViolation(debt.getName() + " is secured by " + name + ", and the two have to be in"
                    + " the same set of books. Take that off " + debt.getName() + " first, then move them both.");
            }
        }

        if (Boolean.TRUE.equals(request.unsecured())) {
            if (request.securedByAccountId() != null) {
                throw new DomainRuleViolation("Say what it is secured by, or that nothing secures it, and not both.");
            }
            return null;
        }
        Long assetId = request.securedByAccountId() != null ? request.securedByAccountId() : account.getSecuredByAccountId();
        if (assetId == null) {
            return null;
        }
        if (assetId.equals(account.getId())) {
            throw new DomainRuleViolation("An account cannot be secured by itself.");
        }
        Account asset = accounts.findByIdAndUserId(assetId, account.getUserId())
            .orElseThrow(() -> new DomainRuleViolation("There is no such account for it to be secured by."));
        if (!type.owed()) {
            throw new DomainRuleViolation("Only a loan or a card can be secured by something, and " + name + " is neither."
                + (request.securedByAccountId() == null ? " Take " + asset.getName() + " off it first." : ""));
        }
        if (asset.getAccountType().owed()) {
            throw new DomainRuleViolation(asset.getName() + " is a debt itself, so nothing can be secured by it.");
        }
        if (!books.equals(asset.getLedgerEntity().getId())) {
            throw new DomainRuleViolation(name + " and " + asset.getName() + " have to be in the same set of books for"
                + " one to be secured by the other.");
        }
        return assetId;
    }

    /**
     * States what the account was worth at the end of a day, signed (negative is owed). The way in
     * for everything no file gives a balance for: a card whose CSV has none, a 401(k) at a custodian
     * this app cannot read, a house. It anchors the balance; rows after that day are added to it.
     */
    @PostMapping("/{id}/balance")
    @Transactional
    public AccountView stateBalance(@PathVariable Long id, @Valid @RequestBody StateBalance request) {
        Long userId = currentUser.id();
        var account = accounts.findByIdAndUserId(id, userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        LocalDate asOf = request.asOf() == null ? LocalDate.now(clock) : request.asOf();
        if (asOf.isAfter(LocalDate.now(clock))) {
            throw new DomainRuleViolation("A balance is something that was true on a day, so the date cannot be in the future.");
        }
        var existing = statements.findByAccountIdAndPeriodEnd(id, asOf);
        if (existing.isPresent() && !"manual".equals(existing.get().getSource())) {
            throw new DomainRuleViolation("An imported statement already gives this account's balance on "
                + Dates.date(asOf) + ". Remove that checkpoint first if it is wrong.");
        }
        existing.ifPresentOrElse(current -> {
            current.setClosingBalance(request.balance());
            statements.saveAndFlush(current);
        }, () -> statements.saveAndFlush(Statement.stated(userId, account, asOf, request.balance())));
        return get(id).getBody();
    }

    /**
     * @param securedByAccountId what a debt is secured by. Left out, it stays as it was
     * @param unsecured true to say that nothing secures it, since leaving the other out changes nothing
     * @param openedOn the day it opened, before which it is counted as nothing. Left out, it stays as it was
     * @param openedNotKnown true to take that day off again
     * @param addFormerMask a last four it used to have. A file that names it is then accepted
     * @param removeFormerMasks those to take off again
     * @param saidBy who said the earlier number: {@code person}, which it is when left out, or {@code assistant}
     */
    public record UpdateAccount(@Size(max = 160) String name, AccountType accountType, Long ledgerEntityId,
                                @Size(max = 4) String mask, @Size(max = 60) String owner, Boolean active,
                                Long securedByAccountId, Boolean unsecured,
                                LocalDate openedOn, Boolean openedNotKnown,
                                @Valid AddFormerMask addFormerMask, List<String> removeFormerMasks,
                                @Pattern(regexp = "person|assistant") String saidBy) {
    }

    /** @param note why it changed, as "replaced as lost in 2019"; may be left out */
    public record AddFormerMask(@NotBlank String mask, @Size(max = 300) String note) {
    }

    /** @param balance signed: negative means owed */
    public record StateBalance(@NotNull BigDecimal balance, LocalDate asOf) {
    }

    @GetMapping("/{id}")
    public ResponseEntity<AccountView> get(@PathVariable Long id) {
        // One row. This used to run the whole balance report and filter in memory — trivial at
        // ten accounts, and the kind of thing that stops being trivial without anyone touching
        // this file again.
        var former = formerMasks.all(currentUser.id());
        var rows = jdbc.query("""
            SELECT account_id, account_name, account_type, ledger_entity_id, currency,
                   is_active, balance, transaction_count, last_activity,
                   balance_source, balance_as_of, cost_basis, mask, owner,
                   secured_by_account_id, opened_on
            FROM v_account_balance
            WHERE user_id = ? AND account_id = ?
            """, (rs, row) -> toView(rs, former), currentUser.id(), id);
        return rows.isEmpty() ? ResponseEntity.notFound().build() : ResponseEntity.ok(rows.getFirst());
    }

    /** What is behind one account: how its balance was reached, its checkpoints, files and months. */
    @GetMapping("/{id}/history")
    public AccountHistoryService.History history(@PathVariable Long id) {
        return histories.of(currentUser.id(), id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such account."));
    }

    /** What the account was worth on past days, on the rules of the net worth lines it is part of. */
    @GetMapping("/{id}/worked-history")
    public NetWorthHistoryService.Line workedHistory(@PathVariable Long id) {
        return worked.account(currentUser.id(), id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such account."));
    }

    private AccountView toView(java.sql.ResultSet rs, Map<Long, List<FormerMask>> former) throws java.sql.SQLException {
        return new AccountView(
            rs.getLong("account_id"),
            rs.getString("account_name"),
            rs.getString("account_type"),
            rs.getLong("ledger_entity_id"),
            rs.getString("currency"),
            rs.getBoolean("is_active"),
            rs.getBigDecimal("balance"),
            rs.getInt("transaction_count"),
            rs.getObject("last_activity", LocalDate.class),
            rs.getString("balance_source"),
            rs.getObject("balance_as_of", LocalDate.class),
            rs.getBigDecimal("cost_basis"),
            rs.getString("mask"),
            rs.getString("owner"),
            rs.getObject("secured_by_account_id", Long.class),
            rs.getObject("opened_on", LocalDate.class),
            former.getOrDefault(rs.getLong("account_id"), List.of()));
    }

    /**
     * @param balanceSource {@code holdings} when the balance is the market value of a positions
     *     snapshot, {@code checkpoint} when it is a statement's or a person's
     *     figure plus what moved since, {@code transactions} when it is the sum of the ledger. A brokerage switches to
     *     the former the moment a positions file is imported, because summing the cash paid in
     *     understates it by every dollar of growth.
     * @param balanceAsOf the snapshot's date, null for a transaction-derived balance. Surfaced so
     *     a stale market value is visibly stale rather than quietly wrong.
     * @param costBasis what the holdings cost, when known — the other half of a gain figure.
     */
    public record AccountView(Long id, String name, String accountType, Long ledgerEntityId,
                              String currency, boolean active, BigDecimal balance,
                              int transactionCount, LocalDate lastActivity,
                              String balanceSource, LocalDate balanceAsOf, BigDecimal costBasis,
                              /** Last four, for recognising the account. Stored on creation and,
                               * until now, never returned — the UI had a "Number" column that
                               * rendered a dash on every row, forever. */
                              String mask,
                              /** Whose it is, as a label. */
                              String owner,
                              /** The account a debt is secured by, when somebody has said so. */
                              Long securedByAccountId,
                              /** The day it opened, when somebody has said so. */
                              LocalDate openedOn,
                              /** The last fours it had before it was given a new number. */
                              List<FormerMask> formerMasks) {
    }

    public record CreateAccount(
        @NotBlank @Size(max = 160) String name,
        @NotNull AccountType accountType,
        @NotNull Long ledgerEntityId,
        @Size(max = 4) String mask,
        @Size(min = 3, max = 3) String currency,
        /** Opaque link reported by an import; never an account number. */
        @Size(max = 255) String externalId,
        @Size(max = 60) String owner) {
    }
}
