CREATE TABLE public.contest (
    id text PRIMARY KEY CHECK (btrim(id) <> ''),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE public.generation (
    contest_id text NOT NULL REFERENCES public.contest,
    id bigint GENERATED ALWAYS AS IDENTITY (MAXVALUE 9007199254740991),
    state text NOT NULL CHECK (state IN ('staged', 'active', 'retired', 'aborted')),
    tuning jsonb NOT NULL,
    tuning_hash text NOT NULL,
    boundary_sequence bigint NOT NULL CHECK (boundary_sequence >= 1),
    ingested_sequence bigint NOT NULL CHECK (ingested_sequence BETWEEN boundary_sequence AND 9007199254740991),
    -- The suffix is durable but invisible to workers until the activation commit.
    through_sequence bigint GENERATED ALWAYS AS (
        CASE WHEN state IN ('active', 'retired') THEN ingested_sequence ELSE boundary_sequence END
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

-- Allocate comparison positions under the generation lock. A job acquires
-- it exclusively at registration and finish, live writers take a shared lock.
CREATE SEQUENCE public.analysis_order;

-- Output identity is independent of the delivery session. Preserve the first writer.
CREATE TABLE public.analysis_result (
    written_order bigint NOT NULL DEFAULT nextval('public.analysis_order'),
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

CREATE TABLE public.recomputation_job (
    contest_id text NOT NULL,
    job_id text NOT NULL,
    generation_id bigint NOT NULL,
    through_sequence bigint NOT NULL,
    request jsonb NOT NULL,
    owners jsonb NOT NULL,
    started_order bigint NOT NULL DEFAULT nextval('public.analysis_order'),
    finished_order bigint,
    finish jsonb,
    report jsonb,
    PRIMARY KEY (contest_id, job_id),
    FOREIGN KEY (contest_id, generation_id, through_sequence) REFERENCES public.generation_event
);

CREATE TABLE public.recomputation_result (
    contest_id text NOT NULL,
    job_id text NOT NULL,
    rule_id text NOT NULL,
    subject text NOT NULL,
    outcome jsonb NOT NULL,
    applied boolean NOT NULL DEFAULT false,
    PRIMARY KEY (contest_id, job_id, rule_id, subject),
    FOREIGN KEY (contest_id, job_id) REFERENCES public.recomputation_job
);
CREATE INDEX applied_recomputation ON public.recomputation_result (contest_id, rule_id, subject) WHERE applied;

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

-- Serialize feed allocation through commit, separately from the generation
-- and ownership locks. Only the first activation creates this contest row.
CREATE TABLE public.commentary_stream (
    contest_id text PRIMARY KEY REFERENCES public.contest,
    through_sequence bigint NOT NULL DEFAULT 0 CHECK (through_sequence BETWEEN 0 AND 9007199254740991)
);

CREATE TABLE public.commentary (
    contest_id text NOT NULL REFERENCES public.commentary_stream,
    id bigint GENERATED ALWAYS AS IDENTITY (MAXVALUE 9007199254740991),
    rule_id text,
    logical_key text,
    subject text,
    entered_feed_at timestamptz,
    PRIMARY KEY (contest_id, id),
    UNIQUE (contest_id, rule_id, logical_key),
    CHECK ((rule_id IS NULL) = (logical_key IS NULL) AND (rule_id IS NULL) = (subject IS NULL))
);

CREATE INDEX commentary_subject ON public.commentary (contest_id, rule_id, subject);

-- A revision with an external position is also an immutable feed entry.
CREATE TABLE public.commentary_revision (
    contest_id text NOT NULL,
    commentary_id bigint NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    author text,
    content jsonb NOT NULL,
    unverified boolean NOT NULL DEFAULT false,
    external_sequence bigint CHECK (external_sequence > 0),
    CHECK (NOT unverified OR external_sequence IS NULL),
    external_event jsonb,
    CHECK ((external_sequence IS NULL) = (external_event IS NULL)),
    CHECK (external_event IS NULL OR (
        external_event->>'token' IS NOT NULL AND external_event->>'type' = 'commentary'
        AND external_event->>'id' = commentary_id::text AND external_event->'data'->>'id' = commentary_id::text
    ) IS TRUE),
    PRIMARY KEY (contest_id, commentary_id, revision),
    FOREIGN KEY (contest_id, commentary_id) REFERENCES public.commentary,
    UNIQUE (contest_id, external_sequence)
);

CREATE UNIQUE INDEX commentary_token ON public.commentary_revision (contest_id, (external_event->>'token'))
    WHERE external_sequence IS NOT NULL;

-- Retain the original response target even after subsequent edits and retries.
CREATE TABLE public.note_request (
    contest_id text NOT NULL,
    request_id text NOT NULL,
    target_id bigint,
    request jsonb NOT NULL,
    commentary_id bigint NOT NULL,
    revision bigint NOT NULL,
    PRIMARY KEY (contest_id, request_id),
    FOREIGN KEY (contest_id, commentary_id, revision) REFERENCES public.commentary_revision
);

CREATE INDEX analysis_subject ON public.analysis_result
    (contest_id, generation_id, rule_id, rule_version, config_hash, subject, sequence DESC);

-- Allocate positions on the contest stream row inside the resource transaction.
-- The row lock lasts until commit, including when a batch rolls back.
CREATE TABLE public.analysis_stream (
    contest_id text PRIMARY KEY REFERENCES public.contest,
    through_sequence bigint NOT NULL DEFAULT 0 CHECK (through_sequence BETWEEN 0 AND 9007199254740991)
);

CREATE TABLE public.analysis_event (
    contest_id text NOT NULL REFERENCES public.analysis_stream,
    sequence bigint NOT NULL CHECK (sequence > 0),
    payload jsonb NOT NULL,
    PRIMARY KEY (contest_id, sequence),
    CHECK (payload ? 'sequence' AND (payload->>'sequence')::bigint = sequence),
    CHECK (payload ? 'type' AND payload->>'type' <> 'sync-complete')
);

-- Immutable collector inputs survive generation replacement and rule upgrades.
CREATE TABLE public.edit_batch (
    contest_id text NOT NULL REFERENCES public.contest,
    source text NOT NULL,
    batch_id text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    payload jsonb NOT NULL,
    PRIMARY KEY (contest_id, source, batch_id)
);

CREATE INDEX batch_files ON public.edit_batch USING gin ((payload -> 'edits') jsonb_path_ops);

CREATE TABLE public.file_mapping (
    contest_id text NOT NULL REFERENCES public.contest,
    request_id text NOT NULL,
    revision bigint GENERATED ALWAYS AS IDENTITY (MAXVALUE 9007199254740991),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    decision jsonb NOT NULL,
    PRIMARY KEY (contest_id, request_id),
    UNIQUE (contest_id, revision)
);

-- Immutable original archives. Sources belong to a contest, across generations.
CREATE TABLE public.source_artifact (
    contest_id text NOT NULL REFERENCES public.contest,
    sha256 text NOT NULL CHECK (length(sha256) = 64),
    content bytea NOT NULL,
    PRIMARY KEY (contest_id, sha256)
);

-- Completed archives form an ordered prefix. A retry resumes with the first
-- missing archive. Credentials and potentially signed URLs stay in memory.
CREATE TABLE public.submission_source (
    contest_id text NOT NULL REFERENCES public.contest,
    submission_id text NOT NULL,
    status text NOT NULL CHECK (status IN ('DOWNLOADING', 'FAILED', 'AVAILABLE')),
    failures integer NOT NULL DEFAULT 0 CHECK (failures >= 0),
    archives jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(archives) = 'array'),
    PRIMARY KEY (contest_id, submission_id)
);
