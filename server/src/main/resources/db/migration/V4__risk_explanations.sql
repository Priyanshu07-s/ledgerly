-- Ledgerly V4 schema: asynchronous AI risk explanation status, model metadata, and retry state (PRD R4, R7).

ALTER TABLE risk_assessments
    ADD COLUMN explanation_status        VARCHAR(24) NOT NULL DEFAULT 'NOT_REQUIRED'
        CHECK (explanation_status IN ('NOT_REQUIRED', 'PENDING', 'READY', 'UNAVAILABLE')),
    ADD COLUMN explanation_model         VARCHAR(128),
    ADD COLUMN explanation_error         TEXT,
    ADD COLUMN explanation_attempts      INT         NOT NULL DEFAULT 0,
    ADD COLUMN explanation_next_retry_at TIMESTAMPTZ,
    ADD COLUMN explained_at              TIMESTAMPTZ;

UPDATE risk_assessments
   SET explanation_status = CASE
       WHEN risk_level = 'HIGH' THEN 'PENDING'
       ELSE 'NOT_REQUIRED'
   END;

CREATE INDEX idx_risk_assessments_explanation_pending
    ON risk_assessments (explanation_status, explanation_next_retry_at, assessed_at, id)
    WHERE risk_level = 'HIGH';
