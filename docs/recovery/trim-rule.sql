-- Run inside the operator's transaction with one reviewed pg_temp.incident row.
-- This file never commits. See generation-recovery.md before use.
DO $repair$
DECLARE
    target record;
    actual_state text;
    affected bigint;
BEGIN
    SELECT * INTO STRICT target FROM pg_temp.incident;
    IF (target.expected_rows BETWEEN 1 AND 10000 AND target.last_write - target.first_write BETWEEN 0 AND 9999) IS NOT TRUE THEN
        RAISE EXCEPTION 'Expected a reviewed batch of 1 to 10000 results';
    END IF;
    PERFORM 1 FROM public.contest WHERE id = target.contest FOR UPDATE;
    PERFORM 1 FROM public.generation
        WHERE contest_id = target.contest AND id = target.keep_id AND state = 'active' FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Expected active fallback is missing'; END IF;
    SELECT state INTO STRICT actual_state FROM public.generation
        WHERE contest_id = target.contest AND id = target.bad_id FOR UPDATE;
    IF actual_state NOT IN ('staged', 'aborted', 'retired') OR actual_state IS DISTINCT FROM target.expected_state THEN
        RAISE EXCEPTION 'Unexpected generation state';
    END IF;
    IF actual_state = 'staged' THEN
        UPDATE public.generation SET state = 'aborted'
            WHERE contest_id = target.contest AND id = target.bad_id;
    END IF;

    -- The inspected high-water range bounds even a rule with many subjects per input.
    DELETE FROM public.analysis_result
        WHERE contest_id = target.contest AND generation_id = target.bad_id
          AND rule_id = target.bad_rule AND rule_version = target.bad_version
          AND config_hash = target.bad_hash AND session_id = target.bad_session
          AND written_order BETWEEN target.first_write AND target.last_write;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> target.expected_rows THEN
        RAISE EXCEPTION 'Reviewed count changed. Expected %, found %', target.expected_rows, affected;
    END IF;
END
$repair$;
