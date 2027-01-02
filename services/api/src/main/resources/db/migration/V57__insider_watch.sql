-- V57: insider filings as they were seen, and what a buyer would have paid then (M13l, D-19, 2027-01-01).
--
-- A record and nothing else. No order, draft, alert or brief reads any of it, and nothing in it is money.
-- Only InsiderWatchService writes it. No person's name is kept: an owner is an officer or a director.

-- One trading day on which the SEC's list was looked at.
CREATE TABLE insider_watch_day (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id       BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    day           DATE        NOT NULL,
    opens_at      TIMESTAMPTZ NOT NULL,
    closes_at     TIMESTAMPTZ NOT NULL,
    -- Only the looks that were answered.
    looks         INTEGER     NOT NULL DEFAULT 1,
    first_look_at TIMESTAMPTZ NOT NULL,
    last_look_at  TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_insider_watch_day_hours CHECK (opens_at < closes_at),
    CONSTRAINT ux_insider_watch_day UNIQUE (user_id, day),
    CONSTRAINT ux_insider_watch_day_tenant UNIQUE (id, user_id)
);

-- A stretch in which it could not be looked at, or a list so full that some may have been missed.
CREATE TABLE insider_watch_trouble (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    -- refused is the SEC asking for fewer requests.
    kind           VARCHAR(20) NOT NULL,
    detail         TEXT        NOT NULL,
    began_at       TIMESTAMPTZ NOT NULL,
    last_at        TIMESTAMPTZ NOT NULL,
    times          INTEGER     NOT NULL DEFAULT 1,
    asks_again_at  TIMESTAMPTZ,
    -- Null until a look was answered again.
    ended_at       TIMESTAMPTZ,
    CONSTRAINT ck_insider_watch_trouble_kind CHECK (kind IN ('refused', 'could_not_ask', 'overran')),
    CONSTRAINT ux_insider_watch_trouble_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_insider_watch_trouble_user ON insider_watch_trouble (user_id, began_at);
CREATE UNIQUE INDEX ux_insider_watch_trouble_open ON insider_watch_trouble (user_id, kind) WHERE ended_at IS NULL;

-- Every Form 4 and 4/A seen on the list, once.
CREATE TABLE insider_filing_seen (
    id                 BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id            BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    accession_number   VARCHAR(20) NOT NULL,
    form               VARCHAR(10) NOT NULL,
    session_day        DATE        NOT NULL,
    -- The number its documents are kept under, which can be the person's.
    kept_under_cik     BIGINT      NOT NULL,
    issuer_cik         BIGINT,
    -- As the filing gives it, made fit to ask a price with. Null when it was not read, or names none.
    symbol             VARCHAR(20),
    -- When the SEC accepted it: by its list, and by the filing's own header when that was read.
    listed_accepted_at TIMESTAMPTZ,
    accepted_at        TIMESTAMPTZ,
    first_seen_at      TIMESTAMPTZ NOT NULL,
    -- How long before that the list had last been read. Null on the first look of a day. A long one means
    -- the filing may have been there to see for that long, so it says nothing about the SEC's delay.
    since_last_look    NUMERIC(12,3),
    -- The SEC's own clock on the answer that had it, for holding this computer's against.
    sec_clock_at       TIMESTAMPTZ,
    -- What InsiderPurchaseRules made of it. Null until it has been read.
    verdict            VARCHAR(20),
    tries              INTEGER     NOT NULL DEFAULT 0,
    try_again_at       TIMESTAMPTZ,
    CONSTRAINT ck_insider_filing_seen_accession CHECK (accession_number ~ '^\d{10}-\d{2}-\d{6}$'),
    CONSTRAINT ck_insider_filing_seen_verdict CHECK (verdict IN ('recorded', 'amendment', 'before_open',
        'seen_too_late', 'owners', 'not_an_insider', 'no_purchase', 'not_priced', 'too_small', 'low_price',
        'company_repeated', 'unreadable', 'not_read')),
    CONSTRAINT ux_insider_filing_seen UNIQUE (user_id, accession_number),
    CONSTRAINT ux_insider_filing_seen_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_insider_filing_seen_waiting ON insider_filing_seen (user_id) WHERE verdict IS NULL;

CREATE TABLE insider_purchase (
    id                 BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id            BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    filing_id          BIGINT        NOT NULL,
    session_day        DATE          NOT NULL,
    issuer_cik         BIGINT        NOT NULL,
    issuer_name        TEXT,
    relationship       VARCHAR(30)   NOT NULL,
    dollars            NUMERIC(19,4) NOT NULL,
    lowest_price       NUMERIC(19,6) NOT NULL,
    -- The close of that day for the share and for SPY. official is every exchange's trades, daily is the
    -- price source's own daily close, asked for when the day is no longer the newest.
    close              NUMERIC(19,6),
    spy_close          NUMERIC(19,6),
    close_from         VARCHAR(10),
    -- Why there will be none.
    close_not_had      TEXT,
    close_ask_again_at TIMESTAMPTZ,
    created_at         TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT fk_insider_purchase_filing FOREIGN KEY (filing_id, user_id)
        REFERENCES insider_filing_seen (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_insider_purchase_relationship CHECK (relationship IN ('officer', 'director', 'officer and director')),
    CONSTRAINT ck_insider_purchase_figures CHECK (dollars > 0 AND lowest_price > 0 AND close > 0 AND spy_close > 0),
    CONSTRAINT ck_insider_purchase_close_from CHECK (close_from IN ('official', 'daily')),
    CONSTRAINT ck_insider_purchase_close CHECK ((close IS NULL) = (close_from IS NULL)
        AND (close IS NULL) = (spy_close IS NULL) AND (close IS NULL OR close_not_had IS NULL)),
    CONSTRAINT ux_insider_purchase_filing UNIQUE (filing_id),
    CONSTRAINT ux_insider_purchase_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_insider_purchase_company ON insider_purchase (user_id, issuer_cik);

-- What the share, and SPY, could be bought and sold at when it was seen and a little after.
CREATE TABLE insider_purchase_quote (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id       BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    purchase_id   BIGINT      NOT NULL,
    moment        VARCHAR(10) NOT NULL,
    due_at        TIMESTAMPTZ NOT NULL,
    -- Null until it was asked for, and for good when it never was.
    asked_at      TIMESTAMPTZ,
    -- had, no_quote (the source answered and has none), could_not_ask (no answer), closed (the market was),
    -- missed (this app was not running then) or no_ticker. Null until it is due.
    outcome       VARCHAR(20),
    detail        TEXT,
    -- Null is a side nobody was quoting. It is never zero.
    bid           NUMERIC(19,6),
    ask           NUMERIC(19,6),
    quoted_at     TIMESTAMPTZ,
    price         NUMERIC(19,6),
    traded_at     TIMESTAMPTZ,
    spy_bid       NUMERIC(19,6),
    spy_ask       NUMERIC(19,6),
    spy_quoted_at TIMESTAMPTZ,
    spy_price     NUMERIC(19,6),
    spy_traded_at TIMESTAMPTZ,
    source        VARCHAR(20),
    -- Whose quotes: iex is one exchange.
    feed          VARCHAR(20),
    CONSTRAINT fk_insider_purchase_quote_purchase FOREIGN KEY (purchase_id, user_id)
        REFERENCES insider_purchase (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_insider_purchase_quote_moment CHECK (moment IN ('sight', 'minute_1', 'minute_5')),
    CONSTRAINT ck_insider_purchase_quote_outcome CHECK (outcome IN ('had', 'no_quote', 'could_not_ask', 'closed',
        'missed', 'no_ticker')),
    CONSTRAINT ck_insider_purchase_quote_had CHECK (outcome = 'had'
        OR (bid IS NULL AND ask IS NULL AND price IS NULL)),
    CONSTRAINT ck_insider_purchase_quote_prices CHECK (bid > 0 AND ask > 0 AND price > 0
        AND spy_bid > 0 AND spy_ask > 0 AND spy_price > 0),
    CONSTRAINT ux_insider_purchase_quote UNIQUE (purchase_id, moment),
    CONSTRAINT ux_insider_purchase_quote_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_insider_purchase_quote_due ON insider_purchase_quote (user_id, due_at) WHERE outcome IS NULL;

INSERT INTO schema_notes (note)
VALUES ('V57: insider_watch_day, insider_watch_trouble, insider_filing_seen, insider_purchase and insider_purchase_quote, a record of insider filings as they were seen (M13l).');
