-- One reviewed private job, inside the operator's transaction. Retain the
-- registration and never resume this ID. An applied or finished job is ineligible.
DO $repair$
DECLARE
    target record;
    affected bigint;
BEGIN
    SELECT * INTO STRICT target FROM pg_temp.incident;
    IF (target.expected_rows BETWEEN 1 AND 10000) IS NOT TRUE THEN
        RAISE EXCEPTION 'Expected a reviewed batch of 1 to 10000 results';
    END IF;
    PERFORM 1 FROM public.contest WHERE id = target.contest FOR UPDATE;
    PERFORM 1 FROM public.recomputation_job
        WHERE contest_id = target.contest AND job_id = target.bad_job AND generation_id = target.generation
          AND started_order = target.started AND finished_order IS NULL AND report IS NULL AND finish IS NULL FOR UPDATE;
    IF NOT FOUND OR EXISTS (SELECT 1 FROM public.recomputation_result
        WHERE contest_id = target.contest AND job_id = target.bad_job AND applied) THEN
        RAISE EXCEPTION 'Expected an unfinished private job';
    END IF;
    DELETE FROM public.recomputation_result
    WHERE contest_id = target.contest AND job_id = target.bad_job AND rule_id = target.bad_rule
      AND NOT applied AND subject IN (
        SELECT subject FROM public.recomputation_result
        WHERE contest_id = target.contest AND job_id = target.bad_job AND rule_id = target.bad_rule
          AND subject BETWEEN target.first_subject AND target.last_subject AND NOT applied LIMIT 10001
    );
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> target.expected_rows THEN RAISE EXCEPTION 'Reviewed job count changed'; END IF;
END
$repair$;
