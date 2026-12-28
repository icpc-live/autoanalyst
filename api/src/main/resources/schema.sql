CREATE TABLE public.contest (
    id text PRIMARY KEY CHECK (btrim(id) <> ''),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE public.generation (
    contest_id text NOT NULL REFERENCES public.contest,
    id bigint GENERATED ALWAYS AS IDENTITY (MAXVALUE 9007199254740991),
    state text NOT NULL CHECK (state IN ('staged', 'active', 'aborted')),
    tuning jsonb NOT NULL,
    tuning_hash text NOT NULL,
    boundary_sequence bigint NOT NULL CHECK (boundary_sequence >= 1),
    ingested_sequence bigint NOT NULL CHECK (ingested_sequence BETWEEN boundary_sequence AND 9007199254740991),
    -- The suffix is durable but invisible to workers until the activation commit.
    through_sequence bigint GENERATED ALWAYS AS (
        CASE WHEN state = 'active' THEN ingested_sequence ELSE boundary_sequence END
    ) STORED,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (contest_id, id)
);

CREATE UNIQUE INDEX one_active_generation ON public.generation (contest_id) WHERE state = 'active';
CREATE UNIQUE INDEX one_staged_generation ON public.generation (contest_id) WHERE state = 'staged';

-- A null submission_id is a contest metadata replacement. Every other row is a
-- complete effective submission replacement, including observed rejudgements.
CREATE TABLE public.generation_event (
    contest_id text NOT NULL,
    generation_id bigint NOT NULL,
    sequence bigint NOT NULL CHECK (sequence BETWEEN 1 AND 9007199254740991),
    submission_id text,
    contest_time_ms bigint,
    recorded_at timestamptz NOT NULL,
    payload jsonb NOT NULL,
    original_metadata jsonb,
    CHECK ((submission_id IS NULL) = (original_metadata IS NOT NULL)),
    PRIMARY KEY (contest_id, generation_id, sequence),
    FOREIGN KEY (contest_id, generation_id) REFERENCES public.generation,
    CHECK ((submission_id IS NULL) = (contest_time_ms IS NULL)),
    CHECK (payload ? 'type' AND payload->>'type' = CASE WHEN submission_id IS NULL THEN 'contest.v1' ELSE 'run.v1' END)
);

CREATE INDEX submission_history ON public.generation_event (contest_id, generation_id, submission_id, sequence DESC);

-- The latest row per resource is its durable current state. Replays and reads
-- use the same payload, without a second copy or a separately updated cache.
CREATE VIEW public.generation_state AS
    SELECT DISTINCT ON (e.contest_id, e.generation_id, e.submission_id) e.*
    FROM public.generation_event e
    JOIN public.generation g ON g.contest_id = e.contest_id AND g.id = e.generation_id
    WHERE e.sequence <= g.through_sequence
    ORDER BY e.contest_id, e.generation_id, e.submission_id, e.sequence DESC;

-- Retain retired registration IDs so a delayed registration retry cannot revive a writer.
CREATE TABLE public.worker_session (
    contest_id text NOT NULL REFERENCES public.contest,
    session_id text NOT NULL,
    worker_id text NOT NULL,
    registration jsonb NOT NULL,
    last_heartbeat_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    closed_at timestamptz,
    generation_id bigint,
    received_through bigint NOT NULL DEFAULT 0 CHECK (received_through >= 0),
    PRIMARY KEY (contest_id, session_id),
    FOREIGN KEY (contest_id, generation_id) REFERENCES public.generation,
    CHECK (generation_id IS NOT NULL OR received_through = 0)
);

CREATE UNIQUE INDEX worker_registration ON public.worker_session (contest_id, (registration->>'registrationId'));
CREATE UNIQUE INDEX current_worker ON public.worker_session (contest_id, worker_id) WHERE closed_at IS NULL;
CREATE UNIQUE INDEX scoreboard_owner ON public.worker_session (contest_id)
    WHERE closed_at IS NULL AND registration->>'scoreboard' = 'true';

-- Keep one replaceable snapshot per generation, independent of worker checkpoints.
CREATE TABLE public.scoreboard (
    contest_id text NOT NULL,
    generation_id bigint NOT NULL,
    session_id text NOT NULL,
    snapshot jsonb NOT NULL,
    PRIMARY KEY (contest_id, generation_id),
    FOREIGN KEY (contest_id, generation_id) REFERENCES public.generation,
    FOREIGN KEY (contest_id, session_id) REFERENCES public.worker_session
);

-- Output identity is independent of the delivery session. Preserve the first writer.
CREATE TABLE public.analysis_result (
    contest_id text NOT NULL,
    generation_id bigint NOT NULL,
    sequence bigint NOT NULL,
    rule_id text NOT NULL,
    rule_version text NOT NULL,
    config_hash text NOT NULL,
    subject text NOT NULL,
    session_id text NOT NULL,
    outcome jsonb NOT NULL,
    PRIMARY KEY (contest_id, generation_id, rule_id, rule_version, config_hash, sequence, subject),
    FOREIGN KEY (contest_id, generation_id, sequence) REFERENCES public.generation_event,
    FOREIGN KEY (contest_id, session_id) REFERENCES public.worker_session
);

-- PostgreSQL merges adjacent ranges. A fully caught-up worker needs just one range.
CREATE TABLE public.worker_progress (
    contest_id text NOT NULL,
    generation_id bigint NOT NULL,
    worker_id text NOT NULL,
    assignment text NOT NULL,
    session_id text NOT NULL,
    completed int8multirange NOT NULL,
    PRIMARY KEY (contest_id, generation_id, worker_id, assignment),
    FOREIGN KEY (contest_id, session_id) REFERENCES public.worker_session,
    FOREIGN KEY (contest_id, generation_id) REFERENCES public.generation
);
