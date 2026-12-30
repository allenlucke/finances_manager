-- V48: what companies filed with the SEC, and what has already been said of it (M13c).
--
-- For shares held or watched. None of this is money, and nothing in a balance or in net worth reads it.

-- When each share was last asked about and how that went. `outcome` and `answered_at` are the last real
-- answer. When the SEC could not be asked, `failure` says why and the earlier answer stands.
CREATE TABLE filing_lookup (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id    BIGINT      NOT NULL,
    -- found, nothing_in_range (it is a company, with none since covered_from) or not_carried (the SEC does
    -- not list the ticker). Null until there is an answer.
    outcome        VARCHAR(20),
    answered_at    TIMESTAMPTZ,
    failure        TEXT,
    -- What was filed before this is history and never news, or the first answer would bring a year of it.
    first_asked_at TIMESTAMPTZ NOT NULL,
    last_asked_at  TIMESTAMPTZ NOT NULL,
    ask_again_at   TIMESTAMPTZ NOT NULL,
    -- The first day ever asked about, which is where "none" begins.
    covered_from   DATE        NOT NULL,
    CONSTRAINT fk_filing_lookup_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_filing_lookup_outcome CHECK (outcome IN ('found', 'nothing_in_range', 'not_carried')),
    CONSTRAINT ck_filing_lookup_answer CHECK ((outcome IS NULL) = (answered_at IS NULL)
        AND (outcome IS NOT NULL OR failure IS NOT NULL)),
    CONSTRAINT ux_filing_lookup_security UNIQUE (security_id),
    CONSTRAINT ux_filing_lookup_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_filing_lookup_user ON filing_lookup (user_id);

CREATE TABLE company_filing (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id          BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id      BIGINT      NOT NULL,
    accession_number VARCHAR(20) NOT NULL,
    -- The SEC's number for the company. With the two beside it, it makes the link.
    cik              BIGINT      NOT NULL,
    primary_document TEXT,
    form             VARCHAR(40) NOT NULL,
    filed_on         DATE        NOT NULL,
    accepted_at      TIMESTAMPTZ,
    -- The numbers of an 8-K's items, and what it is in words.
    items            TEXT[]      NOT NULL DEFAULT '{}',
    kind             VARCHAR(20) NOT NULL,
    words            TEXT[]      NOT NULL DEFAULT '{}',
    first_seen_at    TIMESTAMPTZ NOT NULL,
    -- False for one that was there before the share was first asked about.
    is_news          BOOLEAN     NOT NULL,
    -- When a brief had it. Null until one has.
    briefed_at       TIMESTAMPTZ,
    CONSTRAINT fk_company_filing_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_company_filing_accession CHECK (accession_number ~ '^\d{10}-\d{2}-\d{6}$'),
    CONSTRAINT ck_company_filing_kind CHECK (kind IN
        ('results', 'event', 'quarterly_report', 'annual_report', 'insider', 'large_holder', 'other')),
    CONSTRAINT ux_company_filing UNIQUE (user_id, security_id, accession_number),
    CONSTRAINT ux_company_filing_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_company_filing_security ON company_filing (security_id, filed_on DESC);
CREATE INDEX ix_company_filing_unbriefed ON company_filing (user_id) WHERE is_news AND briefed_at IS NULL;

-- An ex-dividend date a brief has said. Each is said once.
CREATE TABLE dividend_notice (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id BIGINT      NOT NULL,
    ex_date     DATE        NOT NULL,
    briefed_at  TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_dividend_notice_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ux_dividend_notice UNIQUE (security_id, ex_date),
    CONSTRAINT ux_dividend_notice_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_dividend_notice_user ON dividend_notice (user_id);

-- An unusual move sent on its own between briefs: once a share a day, inside the cap price alerts have.
CREATE TABLE unusual_move_notice (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id BIGINT      NOT NULL,
    for_date    DATE        NOT NULL,
    message     TEXT        NOT NULL,
    sent_at     TIMESTAMPTZ NOT NULL,
    delivered   BOOLEAN     NOT NULL DEFAULT false,
    CONSTRAINT fk_unusual_move_notice_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ux_unusual_move_notice UNIQUE (security_id, for_date),
    CONSTRAINT ux_unusual_move_notice_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_unusual_move_notice_user ON unusual_move_notice (user_id);

INSERT INTO schema_notes (note)
VALUES ('V48: company_filing and filing_lookup from the SEC, dividend_notice and unusual_move_notice, what has been said (M13c).');
