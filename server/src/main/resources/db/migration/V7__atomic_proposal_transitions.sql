-- Ledgerly V7 schema: atomic PENDING -> EXECUTED/FAILED/REJECTED/EXPIRED transitions without CONFIRMING state (PRD A4).

DO $$
DECLARE
    constraint_name TEXT;
BEGIN
    FOR constraint_name IN
        SELECT c.conname
          FROM pg_constraint c
          JOIN pg_class t ON t.oid = c.conrelid
         WHERE t.relname = 'assistant_action_proposals'
           AND c.contype = 'c'
           AND pg_get_constraintdef(c.oid) LIKE '%CONFIRMING%'
    LOOP
        EXECUTE format('ALTER TABLE assistant_action_proposals DROP CONSTRAINT %I', constraint_name);
    END LOOP;
END $$;

ALTER TABLE assistant_action_proposals
    ADD CONSTRAINT chk_assistant_proposals_status
        CHECK (status IN ('PENDING', 'EXECUTED', 'REJECTED', 'FAILED', 'EXPIRED'));

CREATE OR REPLACE FUNCTION enforce_proposal_argument_immutability()
RETURNS TRIGGER AS $$
BEGIN
    IF NEW.id <> OLD.id
        OR NEW.session_id <> OLD.session_id
        OR NEW.admin_client_id <> OLD.admin_client_id
        OR NEW.action_type <> OLD.action_type
        OR NEW.target_id <> OLD.target_id
        OR NEW.proposed_reason IS DISTINCT FROM OLD.proposed_reason
        OR NEW.expires_at <> OLD.expires_at
        OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'Proposal action, target, owner, session, reason, and expiry are immutable';
    END IF;

    IF OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'Proposal % is already finalized with status %', OLD.id, OLD.status;
    END IF;

    IF NEW.status NOT IN ('EXECUTED', 'REJECTED', 'FAILED', 'EXPIRED') THEN
        RAISE EXCEPTION 'Invalid proposal transition from PENDING to %', NEW.status;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
