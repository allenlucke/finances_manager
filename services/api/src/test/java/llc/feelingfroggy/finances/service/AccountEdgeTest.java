package llc.feelingfroggy.finances.service;

import static org.assertj.core.api.Assertions.assertThat;

import llc.feelingfroggy.finances.service.AccountEdge.Side;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Which rows are money put in or taken out, and which are how the account did. */
@DisplayName("Whether a row crossed an account's edge")
class AccountEdgeTest {

    @ParameterizedTest(name = "{0} ({1})")
    @CsvSource({
        "Electronic Funds Transfer Received (Cash), 1, ACROSS",
        "Electronic Funds Transfer Paid (Cash), -1, ACROSS",
        "WIRE TRANSFER TO BANK (Cash), -1, ACROSS",
        "DIRECT DEPOSIT EXAMPLE PAYROLL (Cash), 1, ACROSS",
        "DEBIT CARD PURCHASE EXAMPLE STORE (Cash), -1, ACROSS",
        "CASH CONTRIBUTION CURRENT YEAR (Cash), 1, ACROSS",
        "Employer Match (Safe Harbor) SPY, 1, ACROSS",
        "TRANSFERRED FROM ANOTHER BROKER (AAPL), 1, ACROSS",
        "JOURNALED CASH, -1, ACROSS",
        "Withdrawal, -1, ACROSS",
        "NORMAL DISTR PARTIAL (Cash), -1, ACROSS",
        "DISTRIBUTION EXAMPLE FUND (SPY) (Cash), 1, INSIDE",
        "DIVIDEND RECEIVED APPLE INC (AAPL) (Cash), 1, INSIDE",
        "DIVIDEND RECEIVED MATCH GROUP (MTCH) (Cash), 1, INSIDE",
        "REINVESTMENT APPLE INC (AAPL) (Cash), 1, INSIDE",
        "INTEREST EARNED (Cash), 1, INSIDE",
        "FOREIGN TAX PAID EXAMPLE (AAPL) (Cash), -1, INSIDE",
        "FEE CHARGED EXAMPLE ADR (Cash), -1, INSIDE",
        "Transfer fee, -1, INSIDE",
        "REDEMPTION FROM CORE ACCOUNT (Cash), 1, INSIDE",
        "Exchange In SPY, 1, INSIDE",
        "EXPIRED CALL (AAPL) APPLE INC (Cash), -1, INSIDE",
        "Exchanges, 1, INSIDE",
        "Exchanges, -1, INSIDE",
        "REVENUE CREDIT, 1, INSIDE",
        "Initial Allocation (Made Up Plan) SPY, 1, INSIDE",
        "Transfer of assets, 1, ACROSS",
        "Transfer of assets from an exchange, 1, ACROSS",
        "Employer credit, 1, ACROSS",
        "Initial deposit, 1, ACROSS",
        "Initial contribution allocation, 1, ACROSS",
        "SOMETHING NOBODY HAS SEEN, 1, UNKNOWN",
    })
    void eachKindOfRow(String description, int sign, Side side) {
        assertThat(AccountEdge.of(description, sign)).isEqualTo(side);
    }
}
