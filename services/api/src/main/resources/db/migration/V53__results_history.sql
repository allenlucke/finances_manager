-- V53: the days companies reported results, years back, for studying them (M13d).
--
-- Kept apart from company_filing on purpose. That table is what is new about a share, and a brief, a
-- symbol's page and Needs a look read it. Only EventStudyService reads this one, so nothing in it can ever
-- be news. None of it is money.

-- "Somebody studied this company's results days, and wants them this far back." Filled in by the scheduled
-- run, a few at a time after the ordinary look at filings (ResultsHistoryService).
CREATE TABLE results_history (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id       BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id   BIGINT      NOT NULL,
    wanted_from   DATE        NOT NULL,
    -- found, nothing_in_range (the SEC has it, with no results since wanted_from) or not_carried (the SEC
    -- does not list the ticker). Null until all of the days wanted have an answer.
    outcome       VARCHAR(20),
    answered_at   TIMESTAMPTZ,
    -- How far back has been read so far. A company with many filings takes several runs.
    covered_from  DATE,
    -- Why the SEC could not be asked the last time. Not an answer: what is kept stands.
    failure       TEXT,
    last_asked_at TIMESTAMPTZ,
    ask_again_at  TIMESTAMPTZ,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_results_history_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_results_history_outcome CHECK (outcome IN ('found', 'nothing_in_range', 'not_carried')),
    CONSTRAINT ck_results_history_answer CHECK ((outcome IS NULL) = (answered_at IS NULL)),
    CONSTRAINT ck_results_history_whole CHECK (outcome IS NULL OR outcome = 'not_carried'
        OR (covered_from IS NOT NULL AND covered_from <= wanted_from)),
    CONSTRAINT ux_results_history_security UNIQUE (security_id),
    CONSTRAINT ux_results_history_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_results_history_user ON results_history (user_id);
CREATE TRIGGER trg_results_history_updated BEFORE UPDATE ON results_history
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

-- One 8-K with item 2.02. The same filing can be in company_filing as well, and a study counts it once, by
-- its number.
CREATE TABLE results_filing (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id          BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id      BIGINT      NOT NULL,
    accession_number VARCHAR(20) NOT NULL,
    filed_on         DATE        NOT NULL,
    accepted_at      TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_results_filing_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_results_filing_accession CHECK (accession_number ~ '^\d{10}-\d{2}-\d{6}$'),
    CONSTRAINT ux_results_filing UNIQUE (security_id, accession_number),
    CONSTRAINT ux_results_filing_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_results_filing_user ON results_filing (user_id);

INSERT INTO schema_notes (note)
VALUES ('V53: results_history and results_filing, results days back to 2016 for event studies (M13d).');
